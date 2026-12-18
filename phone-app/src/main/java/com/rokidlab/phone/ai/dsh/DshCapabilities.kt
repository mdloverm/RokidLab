package com.rokidlab.phone.ai.dsh

import org.json.JSONArray
import org.json.JSONObject

/**
 * 阶段 D（2026-11-24）：`dsh.capabilities` 能力声明 → Lab 实际授予面。
 *
 * ## 官方形态（报告 §3 实测统计，6802 包 / 103 包含有该字段）
 * 插件 `package.json` 里的 `dsh.capabilities: string[]`，取值是能力标识：
 * `tools:register`(76) / `network:egress`(26) / `fs:read`(11) / `subprocess`(9) /
 * `fs:write`(7) / `sessions:read|write`(7) / `system-prompt:write`(4) /
 * `global-hook`(3) / `mcp-server`(1) / `credentials:read`(2)。括号内是实测包数。
 *
 * ## 🚨 2026-11-24 关键修正：本表的旧前提是错的
 *
 * **旧结论（已废）**：「Lab 插件跑在 WebView 沙箱，拿不到进程 ⇒ 绝大多数能力架构性给不了」。
 * 这个判断把「**插件宿主**」当成了「**Lab 的执行能力**」，两者是完全不同的东西：
 *
 * - **Lab 的执行能力是完整的**（实测确认，非推测）：
 *   - proot Ubuntu 24.04 arm64（bash/coreutils/apt），`ProotShell`，并发 2、单命令 ≤600s；
 *   - Python / Node 24 / Java 21 / FFmpeg（容器内按需安装）；
 *   - **125 个 AI 工具 / 27 个 provider / 18 个域**（`check_tool_wiring.py` 实测）；
 *   - 无障碍服务（任意 App 的 UI 树读取 + 手势 + 按键 + 文本）；
 *   - FileWorkspace（project/downloads 双 scope，含 `apply_patch` / `restore_file`）；
 *   - 本地 HTTP 服务（AixHttpServer / 预览端口 / MCP stdio 桥）；
 *   - 眼镜通道（CXR + LabLink 7700 + ADB）；
 *   - MCP client（https / 回环 http / **容器内 stdio**）。
 *
 * - **缺的从来不是能力，是「插件 → 能力」的那座桥**。而这座桥 Lab 也已经建好了，
 *   只是**只接了 AIUI 页面这一侧**：
 *
 *   `Android.callTool(name, args, cbId)`（AiuiWebHost，JS bridge）
 *     → `ToolGateway.call`（域白名单 + DENY_TOOLS + cbId 幂等）
 *     → `ApprovalGate.preExecute(ToolSource.AIUI_PAGE, …)`（11 个 guard 全序）
 *     → `ToolRegistry.execute` → 125 个工具
 *
 *   所以给 dsh 插件开放能力 = **在同一座桥上再加一个 `ToolSource`**，不是重建执行环境。
 *
 * ## 因此本表的语义从「能不能做到」改成「**桥通没通**」
 * - [Grant.GRANTED] —— WebView 自身就有（网络出站）；
 * - [Grant.BRIDGED] —— **Lab 有真实承载，且已有现成工具/通道，接线即可用**
 *   （`bridge` 字段写明承载方：哪个域 / 哪个类 / 哪个工具）；
 * - [Grant.PARTIAL] —— 只有降级替身或只能观察不能干预；
 * - [Grant.GATED] —— 有通道但必须过判定链，且**当前未接线**；
 * - [Grant.DENIED] —— Lab **刻意不给**（安全边界选择，不是能力缺失）。
 *
 * ## 2026-12-14 拍板：`credentials:read` 以实现为准（口径修正）
 *
 * 旧结论（已废）：「credentials:read 是唯一 DENIED」。但 `DshCtxServiceBridge` 的
 * `ctx.credentials.resolve()` 早在 2026-11-25 就按用户拍板接成了真实现（回当前 provider
 * 的 key），能力表却仍写 DENIED——文档与实现打架，插件作者按哪边写都会被骗。
 * 现以实现为准：**WIRED**，真实边界写在 [TABLE] 的 bridge 字段（仅当前 provider +
 * ref 白名单；本地模型档恒 undefined）。API key 仍不写日志、不落盘、不进台账。
 */
object DshCapabilities {

    /** 一条能力在 Lab 里的授予结论。 */
    enum class Grant {
        /** WebView 内天然拥有（如网络出站）。 */
        GRANTED,

        /**
         * **桥已通、实测可调**（2026-11-25 新增档）。
         *
         * 与 [BRIDGED] 的区别：BRIDGED 是"有承载、接线即可"（设计上成立）；
         * WIRED 是"线已经接好、插件的 `ctx.tools.call()` 现在就能调通"（实现上成立）。
         * 这个区分是刻意的——不允许再用"设计上能行"当"已经能用"。
         */
        WIRED,

        /**
         * **Lab 有真实承载 + 已有现成通路，但插件侧尚未接线**。
         * 与 [GATED] 的区别：区分"差一根线"与"差一道判定/一个决定"。
         */
        BRIDGED,

        /** 只有降级替身，或只能观察不能干预。 */
        PARTIAL,

        /** 有理论通道但当前未接线，且开放前必须过 Lab 判定链。 */
        GATED,

        /** **刻意不给**（安全边界选择，不是能力缺失）。 */
        DENIED,
    }

    /**
     * 一条能力的 Lab 结论。
     *
     * [gate] 是 Lab 真实存在的闸门名（`ToolGuards` 里的类名），[bridge] 是真实承载方
     * （域 / 类 / 工具名）——两者都**不允许编造**，单测会核对闸门名清单。
     */
    data class Verdict(
        val capability: String,
        val grant: Grant,
        val gate: String?,
        /** 真实承载方（如 `files 域（FileWorkspace）`、`shell 域 run_shell + ProotShell`）。 */
        val bridge: String? = null,
    )

    /**
     * 能力 → Lab 结论的**唯一映射表**。未在表内的能力名一律按 [Grant.DENIED] 处理
     * （Fail-closed：新出现的能力默认不给，而不是默认给）。
     */
    private val TABLE: Map<String, Verdict> = listOf(
        // ── WebView 自身就有 ────────────────────────────────
        Verdict(
            capability = "network:egress",
            grant = Grant.GRANTED,
            gate = null,
            bridge = "WebView 出站（DshSandbox 按此声明放开 universal access）",
        ),

        // ── Lab 有承载 + 有现成通路：接线即可 ────────────────
        // 读文件：files 域 4 个只读工具（read_text_file / list_files / search_files /
        // read_code_file）。2026-11-25 起经 `ctx.tools.call` 实测可调。
        Verdict(
            capability = "fs:read",
            grant = Grant.WIRED,
            gate = "PageScopeGuard",
            bridge = "files 域（FileWorkspace，project/downloads 双 scope）",
        ),
        // 写文件：files 域（save_code_file / edit_text_file / apply_patch / move_file / delete_file）
        Verdict(
            capability = "fs:write",
            grant = Grant.WIRED,
            gate = "RiskApprovalGuard",
            bridge = "files 域（FileWorkspace + apply_patch）",
        ),
        // 起子进程：shell 域 16 个工具（run_shell / run_script / install_packages），
        // 真承载是 proot Ubuntu；分档由 ShellStageAnalyzer（按是否碰 /mnt/lab 真实数据）。
        // 2026-11-25：`DshToolScope` 已授权该域，插件经 `ctx.tools.call("run_shell", …)`
        // 走 ToolGateway(DSH_PLUGIN) → ShellStageGuard 分阶段审批，**实测链路通**。
        Verdict(
            capability = "subprocess",
            grant = Grant.WIRED,
            gate = "ShellStageGuard",
            bridge = "shell 域 run_shell → ProotShell（proot Ubuntu 24.04，并发 2、≤600s）",
        ),
        // 读会话：**只到关键词检索级**（search_past_conversations）。
        // list_sessions / read_session / session_trace 属 PageScope.DENY_TOOLS：
        // 对第三方制品（页面与插件同一性质）不给"批量枚举 + 整段事件流导出"。
        // ⇒ 这条能力**确实能用**，但边界比字面窄，UI 不许说成"能读全部会话"。
        Verdict(
            capability = "sessions:read",
            grant = Grant.WIRED,
            gate = "PageScopeGuard",
            bridge = "info 域（AgentSessionManager + 事件流 session_trace）",
        ),
        // 起 MCP server：Lab 的 McpStdioBridge **就是**在容器里跑 python 桥把 stdio MCP
        // 包成回环 HTTP，再经 McpRegistry 接入。插件带一个 stdio MCP server 即可。
        Verdict(
            capability = "mcp-server",
            grant = Grant.WIRED,
            gate = null,
            bridge = "McpStdioBridge（容器 python 桥 → McpRegistry 动态 provider）",
        ),
        // 注册工具给 agent：宿主半已接线（2026-12-17 第 2 步 A/B 口径修正）。
        // 插件走 Cordis 服务模块 `ctx.tools.register` → 容器内翻译器（host-translator.mjs）
        // → DshHostToolRegistry.publish → ToolRegistry 动态 provider（DshHostToolProvider，
        // DOMAIN_DSH）。工具默认关、调用过 ToolEnabledGuard + RiskApprovalGuard（EXTERNAL
        // 一律 Ask/问不到拒）；提示词段走尾消息 `<plugin_prompts>`。DOMAIN_DSH 不对 AIUI
        // 页面开放（PageScope.ALLOWED_DOMAINS），只在对话 / 计划 / 眼镜路径可用。
        // 未接线的只剩 client 半（WebView 插件 `client.js` 的闭包无法内省，只能走宿主半）。
        Verdict(
            capability = "tools:register",
            grant = Grant.WIRED,
            gate = "RiskApprovalGuard",
            bridge = "宿主半 ctx.tools.register → DshHostToolRegistry → ToolRegistry 动态 provider（DshHostToolProvider；client 半未接线）",
        ),

        // ── 只能观察 / 只有替身 ──────────────────────────────
        // 全局钩子：Lab 无 cordis 内核的拦截面，但事件流 + DshEventPush 已能把
        // agent 生命周期推给 WebView —— 能看见，不能改写。
        Verdict(
            capability = "global-hook",
            grant = Grant.PARTIAL,
            gate = null,
            bridge = "事件流 + DshThemePush.pushEvent（只观察，不能拦截/改写）",
        ),
        // 写会话：AgentSessionManager 有追加/收尾 API，但没有"外部写入"的工具出口
        // （只有 AI 自己发消息这一条路径）。要做需新增一个受控工具。
        Verdict(
            capability = "sessions:write",
            grant = Grant.GATED,
            gate = "RiskApprovalGuard",
            bridge = "AgentSessionManager（有 API，无外部工具出口）",
        ),
        // 改系统提示词：PromptGuardrails.PROJECT_RULES_FILE 是唯一产地，逐轮注入 system。
        // 通道存在（写这个文件即可），但对第三方插件开放需明确授权。
        Verdict(
            capability = "system-prompt:write",
            grant = Grant.GATED,
            gate = "RiskApprovalGuard",
            bridge = "PromptGuardrails.PROJECT_RULES_FILE（唯一产地）",
        ),

        // ── 按实现接线（2026-12-14 口径修正，见类 KDoc）────────────
        // ctx.credentials.resolve 的真实实现：只解析「当前 provider 的 key 引用」，
        // ref 白名单 <PROVIDER>_API_KEY / LLM_API_KEY / API_KEY，其余返回 undefined；
        // 本地模型档（无 key）恒 undefined。key 不写日志、不落盘、不进台账。
        Verdict(
            capability = "credentials:read",
            grant = Grant.WIRED,
            gate = null,
            bridge = "DshCtxServiceBridge.resolveCredentialJson" +
                "（仅当前 provider + ref 白名单；其余 ref → undefined）",
        ),
    ).associateBy { it.capability }

    /** 单条能力的结论（未知名 → DENIED，fail-closed）。 */
    fun verdict(capability: String): Verdict =
        TABLE[capability] ?: Verdict(capability, Grant.DENIED, null)

    /**
     * 一批能力的结论汇总。
     *
     * 空数组 = 插件未声明任何能力（不是"无限制"，是"没说要什么"）。
     */
    data class Summary(
        val verdicts: List<Verdict>,
        val unknown: List<String>,
    ) {
        val declared: Int get() = verdicts.size
        val granted: Int get() = verdicts.count { it.grant == Grant.GRANTED }
        val wired: Int get() = verdicts.count { it.grant == Grant.WIRED }
        val bridged: Int get() = verdicts.count { it.grant == Grant.BRIDGED }
        val partial: Int get() = verdicts.count { it.grant == Grant.PARTIAL }
        val gated: Int get() = verdicts.count { it.grant == Grant.GATED }
        val denied: Int get() = verdicts.count { it.grant == Grant.DENIED }

        /** 至少有一条能力在 Lab 里能真正用上（含"接线即可"的 BRIDGED）。 */
        val hasUsable: Boolean
            get() = granted > 0 || wired > 0 || bridged > 0 || partial > 0

        /** 有多少条是"Lab 有承载、只差接线"——用于提示"这插件在 Lab 里其实跑得起来"。 */
        val readyToBridge: Int get() = bridged

        /**
         * 该插件在 Lab 里的"能否装"结论：
         * 声明了能力但一条都用不上 ⇒ 插件在 Lab 里跑不起来（应为警告态）；
         * 未声明任何能力 ⇒ 不表态（很多纯 UI 插件不需要声明）。
         */
        val incompatible: Boolean get() = verdicts.isNotEmpty() && !hasUsable
    }

    fun summarize(capabilities: List<String>): Summary {
        val vs = ArrayList<Verdict>(capabilities.size)
        val unknown = ArrayList<String>()
        for (raw in capabilities) {
            val name = raw.trim()
            if (name.isEmpty()) continue
            if (!TABLE.containsKey(name)) unknown += name
            vs += verdict(name)
        }
        return Summary(vs, unknown)
    }

    /**
     * 从 package.json 文本解析 `dsh.capabilities`。
     *
     * 兼容三种写法（实测插件包有差异）：
     * - `dsh: { capabilities: [...] }`（标准）；
     * - `"dsh.capabilities": [...]`（扁平键，少数包）；
     * - 缺失 → 空表（不是错误：大量纯 UI 插件不声明）。
     *
     * 非字符串元素跳过（不做类型强转——`{name:"x"}` 这种对象形态不是官方形态）。
     */
    fun parseFromPackageJson(json: String): List<String> {
        val root = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return emptyList()
        }
        val arr: JSONArray = root.optJSONObject("dsh")?.optJSONArray("capabilities")
            ?: root.optJSONArray("dsh.capabilities")
            ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            // optString 会把数字/布尔转成字符串，这里只认真正的 JSON 字符串
            val v = arr.opt(i)
            if (v is String && v.isNotBlank()) out += v.trim()
        }
        return out
    }
}
