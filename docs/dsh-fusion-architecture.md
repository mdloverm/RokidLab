# Lab 融合 DSH 架构方案

> 2026-11-27。用户明确纠偏后的正式方案：**Lab = 手机上的第三方 DSH 发行版**，不是"Lab 里另跑一个 DSH"。
> 内核形态已拍板：**真 cordis 内核**（proot Node 24.21，published `@deepseek-ai/dsh@0.2.2-rc.5`）。
> 配套核实见 `dsh-real-engine-feasibility.md`（GO 结论与依赖版本仍有效；其 §6"并存+桥"措辞以本文为准作废）。

---

## 0. 目标定义（融合 vs 拼装）

**错**（上一版）：Lab AI 主循环 + 独立 DSH 引擎进程，中间 loopback RPC 桥 → 两个大脑、两套插件体系、两套工具登记。

**对**（本文）：一个系统、一个内核、一个循环、一套插件体系。

| 维度 | 融合后 |
|---|---|
| 产品形态 | 打开 App = DSH（Lab 品牌作为发行版标识，不再是"AI 助手 + DSH 插件中心"两个入口） |
| agent 循环 | DSH `agent-loop`（cordis 服务），**替换** `AiConversationService`；无第二循环 |
| 插件体系 | cordis bundle + `cordis.patch.yml` **唯一**；`dsh plugin add` 装的就是这个系统的插件 |
| 工具 | Lab 125 工具用 `ctx.tools.register(defineTool(...))` 注册成 cordis 工具，与 DSH 原生工具同一张表 |
| 审批 | Lab `ApprovalGate` 长进 cordis `tools/pre-execute` waterfall（官方扩展点），不再是旁路 |
| 模型 | Lab 模型系统做成 DSH llm adapter（custom provider 接现有账号/凭据） |
| 眼镜 / HUD / 双端 | DSH 的 client surface（对标 dsh-Go 原生 UI），不是另一个通道 |
| UI | Compose 承载 DSH 会话/插件视图，取代 WebView stub 宿主 `host.js` |

---

## 1. 为什么这是"完整使用所有插件"的唯一解

插件在 DSH 里本质是 cordis bundle（`apply(ctx)` + `inject` + `ctx.provide/inject` + `ctx.on/effect`）。
只有真 cordis 内核能原生满足这套语义。 stub 宿主（现 `host.js`）无论补多少门面都装不了 host 半边插件。
**融合 + 真内核 = 插件不需要为 Lab 做任何适配，直接跑官方生态。**

---

## 2. 分层架构

```
┌─────────────────────────────────────────────────────────┐
│ Compose 原生 UI（Lab 发行版外壳）                          │
│  会话页 / 插件中心 / 眼镜 HUD / 设置                       │
│  ← 消费 headless --json 事件流（唯一数据源）               │
├─────────────────────────────────────────────────────────┤
│ Kotlin 宿主服务层（原 Lab 能力，改造成 cordis 服务的后端）   │
│  LabToolService · LabApprovalService · LabModelService    │
│  LabGlassesService · LabCredentialService                 │
│  ↑ 这些不是"被 RPC 调用的外挂"，而是 DSH 服务的实现提供者   │
├───────────────────── 进程边界（JSONL / loopback）──────────┤
│ @deepseek-ai/dsh@0.2.2-rc.5（proot Node 24.21，真内核）   │
│  cordis + agent-loop + agent-preset + tools registry      │
│  ┌───────────────────────────────────────────────┐       │
│  │ profile "lab"                                  │       │
│  │  bundles: dsh-base, dsh-agent-preset,          │       │
│  │           @lab/phone-runtime, <第三方插件...>    │       │
│  │  cordis.patch.yml（Lab 覆盖 + 用户插件层）        │       │
│  └───────────────────────────────────────────────┘       │
│  @lab/phone-runtime（Lab 写的 bundle，融合的关键接缝）       │
│    apply(ctx):                                            │
│      ctx.tools.register(125 个 Lab 工具)                   │
│      ctx.on('tools/pre-execute', LabApproval 桥)           │
│      ctx.reflect.provide('lab', phoneBridge)               │
│      ctx.llm.registerAdapter(LabModelAdapter)              │
└─────────────────────────────────────────────────────────┘
```

**关键点**：进程边界仍然存在（Node 在 proot 里），但它只是"CPU/运行时边界"，不是"两个系统边界"。
Kotlin 侧没有自己的 agent 循环，只提供服务实现 + 渲染；DSH 内核是唯一决策者。
这跟 dsh-Go 完全同构（Flutter 也只是原生壳 + 服务实现）。

---

## 3. 融合接缝：`@lab/phone-runtime` bundle

这是整个方案唯一需要新写的 DSH 插件，也是把 Lab 能力"长进" cordis 的地方。

### 3.1 工具注册（Lab 125 工具 → cordis 工具表）

```js
// packages/lab-phone-runtime/src/tools.js
import { defineTool } from '@deepseek-ai/dsh-tools';

export function applyTools(ctx, phone) {
  for (const spec of phone.listTools()) {          // Kotlin 提供工具清单（含 schema）
    ctx.tools.register(defineTool({
      name: spec.name,
      parameters: spec.schema,
      execute: async (args) => phone.callTool(spec.name, args),  // 走 JSONL 回 Kotlin
    }));
  }
  return ctx.effect(() => ctx.tools.unregister(...));  // 卸载回收
}
```

- 工具对 DSH agent 是**原生工具**，与官方 `dsh-tool-*` 同等待遇，模型一次看到一张表；
- 现有 `ToolRegistry` 的 125 工具（27 provider/18 域）不改实现，只加一层 cordis 适配；
- `dsh.capabilities` / `DshToolScope` 的白名单语义迁到 cordis 侧做 `ctx.tools.restrict()` + 原生 guard。

### 3.2 审批链（Lab ApprovalGate → cordis waterfall）

官方扩展点（`packages/core/agent-loop` 的 `tools/pre-execute`，三态 `allow/deny/ask`）：

```js
ctx.on('tools/pre-execute', async (exec, next) => {
  const decision = await phone.approve({
    tool: exec.name, args: exec.arguments,
    source: 'dsh-agent',
  });
  if (decision === 'deny') return { kind: 'deny', reason: decision.reason };
  if (decision === 'ask')  return { kind: 'ask', prompt: decision.prompt };
  return next();                                  // 官方 waterfall：不拥有决策必须 next()
});
```

- Lab 的 12 guard 全序、白名单、眼镜/手机确认通道全部保留，只是入口从 `ApprovalGate.preExecute` 换成 cordis 事件；
- `authorizationSink` 的 ThreadLocal 同线程约束：JSONL handler 线程即工具执行线程，天然满足；
- **不要**绕过 guard 去追求"兼容"——官方 preset 也是靠 waterfall 做审批，这是正统路径。

### 3.3 模型（Lab ProviderCatalog → DSH llm adapter）

```js
ctx.llm.registerAdapter(createLabAdapter({
  baseUrl: `http://127.0.0.1:${shimPort}/v1`,   // Kotlin 侧 OpenAI 兼容 shim
  // key 不出 Kotlin 进程；DSH 引擎只拿 baseUrl
}));
```

- 复用 `DshCtxServiceBridge.llmStreamJson` 半成品，补 `/v1/models` + `/v1/chat/completions` SSE；
- 只绑 127.0.0.1 + 一次性 token（容器内所有进程可达，必须隔离）；
- 凭据型插件的 WorkBuddy 额度走 PC 代理（既有结论），Lab custom provider 填 LAN 地址。

### 3.4 眼镜 / HUD（DSH client surface）

- DSH 的客户端插件（`dsh.client` + `window.__DSH_BOOT__`）负责浏览器 surface；
- Lab 眼镜端实现为 DSH 的**原生 client surface**：订阅同一份 durable 事件流，渲染精简 HUD；
- 现有 `AiChannel` / 双端通道仲裁保留为"surface 路由层"，不再是"第二 AI 入口"。

---

## 4. 会话数据源：`headless --json` 事件流

官方 `packages/bundle/headless/src/json-stream.ts`：从 durable Session 事件派生的有界、有序事件流，
每个事件都是提交点，不携带 durable log 里没有的内容。

- **唯一真相源**：Compose UI、眼镜 HUD、插件中心状态全部消费这条流，取代现在的多头 `AgentStep`/`SessionProjection`；
- `--session-id` 续接同一会话，与 Lab 的 `ChatMsg.turn` 精确编辑语义对齐；
- 这直接解决项目里"过程跑到对话里 / 切会话失忆 / 说做了没动"三类老问题——因为只剩一个事件流。

---

## 5. 现有代码的处置映射

| 现有 | 融合后 |
|---|---|
| `AiConversationService`（3100 行主循环） | **退役**，由 `agent-loop` 替代；能力逐项迁入 `@lab/phone-runtime` |
| `ToolRegistry` 125 工具 | 保留实现，加 cordis `defineTool` 适配层 |
| `ApprovalGate` + 12 guard | 逻辑保留，入口改挂 `tools/pre-execute` waterfall |
| `LlmRegistry` / `ProviderStore` / `SecretStore` | 保留，包成 `/v1` shim + llm adapter |
| `DshCtxServiceBridge` | 升级为正式 shim（补 SSE 端点） |
| `host.js` stub 宿主（1800 行） | **删除**，由真 cordis 替代 |
| `PluginServiceRegistry` / `DshSlotLedger` / `DshServiceBus` | 删除模拟层，真 cordis `reflect.provide/inject` 与 slot 事件 |
| `DshPluginIndex` / `DshPackageSource` / 6 导入器 / `DshPluginCenterSupport` | 保留；插件中心改为调 `dsh plugin add` 真装载 |
| `DshCapabilities` / `DshToolScope` / `DshVersionCompat` | 保留判据语义，迁到 cordis 侧执行 |
| PRoot / NodeAddon / 三套常驻管理器 | 保留，作为内核宿主 |
| AIUI / 眼镜 HUD / 双端通道 | 改造成 DSH surface 路由层 |
| 构建期七道门禁 / `check_tool_wiring.py` | 保留，扩展为 cordis 工具登记校验 |

---

## 6. 分阶段路线

> 原则：每阶段可独立验收、可回滚；真内核先用 headless 跑通，再接 UI。

**P0 内核起航（go/no-go 坐实）**
1. proot 装 `@deepseek-ai/dsh@0.2.2-rc.5` + pnpm，建 `profiles/lab`（`dsh-base` + `dsh-agent-preset`）；
2. `dsh --profile lab --dump-config` 验证装载树；
3. 配 custom provider（指向 Lab shim），`dsh headless --json "say hi"` 跑通，拿到事件流。
→ 验收：一个 DSH agent 能对话，Lab UI 能把事件流渲染出来。

**P1 融合接缝**
1. 写 `@lab/phone-runtime` bundle：工具注册 + `tools/pre-execute` 审批桥 + llm adapter；
2. `AiConversationService` 停止接新会话，DSH 成为唯一循环；
3. 125 工具逐域迁入并跑 `check_tool_wiring` 等价校验。
→ 验收：模型能调用 Lab 工具（如 `make_theme`），审批弹窗走 Lab 通道。

**P2 插件中心真装载**
1. `dsh plugin add` 接 `DshPackageSource` tarball 通道；
2. 装一个真第三方插件（如 `dsh-theme-*`），验证 bundle patch 生效、UI 出现。
→ 验收：官方生态插件在 Lab 里装了就能用。

**P3 UI 与 surface**
1. Compose 消费 `--json` 事件流做会话页；
2. 眼镜 HUD 接同一流；删除 `host.js` 与模拟层。
→ 验收：手机/眼镜看到同一份对话，过程事件不再串到对话里。

**P4 边界收尾**
- 凭据型插件走 PC 代理；桌面 OS 型插件明确标注不支持；版本适配层跟 `DshVersionCompat`。

---

## 7. 风险与边界

- **主循环替换是最大改动**：`AiConversationService` 承载大量历史逻辑（双泳道、预算、压缩、子代理、事件流），迁入 cordis 需逐项对齐，不可一次性切换；用"双跑对照"阶段逐步切流。
- **审批语义差异**：cordis `tools/pre-execute` 是 waterfall（可 `next()` 链），Lab guard 是全序短路；适配时保证"首个 Ask 胜出 / Deny 短路"语义不丢。
- **版本漂移**：锁 published `0.2.2-rc.5`；源码 HEAD 已到 `0.2.3-alpha.2`，跟版需重验 API。
- **loopback 安全**：shim 只绑 127.0.0.1 + 一次性 token；否则插件可读凭据/越权调工具。
- **未验证项**：本机未真正跑起引擎（Node 22.22 < 24.9，安装超时）；P0 第一件事在 proot 真机补这个缺口。
