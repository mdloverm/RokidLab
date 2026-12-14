# Lab 宿主运行须知（dsh-doc 本地配套）

> 这份 `dsh-doc` 是 DeepSeek Harness 官方内置给 agent 看的插件开发契约（上游
> `deepseek-ai/deepseek-harness` 的 `packages/preset/agent-preset/skills/dsh-doc/`，
> HEAD `4b399c39` / dsh 0.2.3-alpha.2），本 App 原样搬运。**它是 DSH 侧的权威契约，
> 不是 Lab 已实现能力的清单。**

## 读取方式（Lab 侧）

- 主入口：`load_skill(name="dsh-doc")` 返回本文所在技能的 outline（章节目录 + 参考文件清单）。
- 参考文档：`load_skill_section(name="dsh-doc", file="references/<文件>.md", section=...)`。
  14 篇 references 与 2 套模板均已随包装入 `filesDir/skills/dsh-doc/`，含子目录。
- 常用索引：`references/host-plugin.md`（bundle/Host 契约）、`references/ui-plugin.md`（UI slot）、
  `references/practices.md`（扩展点强度阶梯 + 投影机制）、`references/compositions.md`（preset）、
  `references/packages.md`（47 组可加载包）。

## 三条硬约束（别踩）

1. **契约 ≠ 现状**。文档里的 `cordis_inspect` / `plugin_manager` / `Runtime.getVersion` /
   `ctx.slots` / `ctx.theme` 都是 **DSH 运行时**的 API。Lab 的 WebView 宿主
   （`assets/dsh_host/host.js`）只实现了其中一部分且是 stub，**不要假设这些服务在 Lab 可用**。
   Lab 的实际兼容边界见项目内 `docs/dsh-full-compat-gap-analysis.md`（尤其 §7 校准）。
2. **只读参考，不授权改动**。官方 `SKILL.md` 明确：加载本技能不授权写 bundle、不授权
   `install_bundle` / `set_plugin`、不授权改 preset/profile。在 Lab 里同理——回答"DSH 怎么做"
   只查证不改文件；要动 Lab 的兼容层代码，走用户明确指令。
3. **版本敏感**。上游明示开发者预览阶段会有破坏兼容变更；`engines.dsh` 必须含 prerelease
   后缀（`^0.2.2` 会拒绝 `0.2.2-alpha.2`）。引用任何 API 前先确认它属于哪个 DSH 版本，
   不要跨版本照搬。

## 与 Lab 的对照要点（速查）

| DSH 概念 | Lab 对应 / 现状 |
|---|---|
| `dsh.bundle.patch`（cordis YAML 组合层） | 无；Lab 只有索引 + 导入器，不执行 patch |
| `ctx.slots.*` + `--dsw-alias-*` token | Compose 无注入席位；`host.js` 是 stub |
| `sessionProjections` / `wire.view` | 有 `SessionProjection`，但未对齐纯同步/同引用/checkpoint 契约 |
| 声明式 `preset-<id>` | 无；Lab 的 persona/工具集硬编码 |
| SKILL.md 技能协议 | ✅ 同源，`SkillRegistry` 同协议（两级渐进披露） |
| MCP bundle（configuration-only） | ✅ Lab 有完整 MCP 栈，更强 |
| 证据纪律（运行时探查→静态契约→未验证声明） | 目前只有静态解析；按此补齐 |

## 词汇命中

用户说「DSH」「DeepSeek Harness」「cordis」「dsh 插件/bundle/preset/skill」「dsh 主题契约」
「lab 兼容 dsh」时加载本技能。与 `aiui-dev` 的边界：那是给 Rokid 眼镜做 AIUI 应用的，
本技能只讲 DSH 自身契约；HUD 悬浮层一律走 `glass_hud`，两者都不用。

## Lab 主题 token 支持矩阵（2026-12-14）

插件经 `ctx.theme` overrideTokens 改 token 时，Lab 的消费范围如下（代码权威：
`DshThemeTokens.kt`，双向映射 + 覆盖层透传）：

| Token | Lab 槽位 | 语义 |
|---|---|---|
| `--dsw-alias-bg-base` | `bg` | 应用底色 |
| `--dsw-alias-bg-layer-1` / `-2` / `-overlay` | `panel` / `panelAlt` / `panelHi` | 面板层级 |
| `--dsw-alias-border-l1` | `border` | 主边框 |
| `--dsw-alias-label-primary/secondary/tertiary/dimmed` | `textBright` / `text` / `muted` / `dim` | 文字四档 |
| `--dsw-alias-brand-primary` | `chat` | 品牌色（聊天） |
| `--dsw-lab-store` / `-mirror` / `-projection` / `-file-manager` / `-adb-tools` / `-hid-gamepad` / `-settings` | 同名模块槽位 | **Lab 私有**模块色（非官方 alias） |

- 上表全部**双向**：Lab 改槽位 → token 随注册表下发到 WebView；插件 overrideTokens 改 token
  → Compose 槽位真实跟手（`effectiveSlotPalette`，token 侧胜出）。
- `label-tertiary/-dimmed` 与全部 `--dsw-lab-*` 按**动态 token** 注入（官方允许，非内置检查项）。
- **只透传、不回填 Compose**（插件可改、web 页面可见，Lab 原生 UI 不受影响）：
  `--dsw-alias-border-l2`、`--dsw-alias-state-{error,idle,success,warn}-primary`、
  `--dsw-specific-sidebar-fill`。
- **插件私有 token**（任意其它 CSS 变量名）：按官方 dynamic token 机制原样注入
  documentElement，Lab 不拦不改；但只有上表列出的会影响 Lab 原生 UI。
- light/dark：所有 token 强制双值（`requiresLightAndDark`）；Lab 槽位派生时 light=dark 同值
  （官方教学：scheme 不变就重复同一值）。
