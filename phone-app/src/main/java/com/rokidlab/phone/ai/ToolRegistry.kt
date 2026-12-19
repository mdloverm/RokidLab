package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokidlab.phone.R
import com.rokidlab.phone.adb.AdbShellClient
import com.rokidlab.phone.adb.TimerScheduler
import com.rokidlab.phone.adb.ui.TimerAction
import com.rokidlab.phone.adb.ui.TimerSchedule
import com.rokidlab.phone.adb.ui.TimerTask
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.ai.tools.toolSchema
import com.rokidlab.phone.ai.verify.EffectVerifiers
import com.rokidlab.phone.model.BrewIndex
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 乐奇 AI 工具注册表（function calling）。
 *
 * 每个工具 = 「元数据」（设置页展示 + 开关）+「声明」（给 AI 看的 JSON Schema）
 * +「执行」（调用本地已有能力）。
 * 工具执行结果回填给 AI 后生成最终回复，再通过现有 TTS 链路发送到眼镜显示并语音播报。
 *
 * 开关状态持久化在 SharedPreferences（[TOOL_PREFS]），关闭的工具不会随请求发送给 AI。
 * 查询类工具（电量/设备信息等）通过 CxrLHiRokidSession.getAdbShellClient() 复用 ADB 通道。
 */
object ToolRegistry {
    private const val TAG = "ToolRegistry"
    private const val TOOL_PREFS = "ai_tool_prefs"
    private const val KEY_PREFIX = "tool_enabled_"

    // ═══════════════════ 工具域（domain）════════════════════════════
    // 每个工具归属一个稳定域；会话按场景声明要装配的域集合（assemble 时 = 域 ∩ 已开启开关），
    // 避免把所有工具 Schema 无条件塞进每次请求 —— 工具越多越必须按需装配（业界 Agent 共识）。
    const val DOMAIN_INFO = "info"          // 基础信息（时间等，几乎总是需要）
    const val DOMAIN_KNOWLEDGE = "knowledge" // 本地知识库检索
    const val DOMAIN_GLASSES = "glasses"    // 眼镜设备（ADB 查询/控制）
    const val DOMAIN_TIMER = "timer"        // 定时提醒/任务
    /**
     * 目标管理域：Muse 式长期目标的建立/推进/回访（create_goal / update_goal / list_goals）。
     *
     * 单独成域而不是塞进 [DOMAIN_TIMER]：定时任务是「到点响一次」的闹钟语义，
     * 目标是「持续盯着、定期回访」的陪伴语义 —— 用户想关掉的心智不同
     * （「别设闹钟」≠「别问我目标进展」）。目标数据存 proactive 包的 GoalStore，
     * 定期回访由 GoalCheck 挂 30 分钟自检链，本域只管对话侧的读写入口。
     */
    const val DOMAIN_GOAL = "goal"          // 目标管理（立目标/推进/回访）
    const val DOMAIN_MEDIA = "media"        // 音乐播放/歌词
    const val DOMAIN_DISPLAY = "display"    // 屏幕展示（图片等，仅手机端显示）
    const val DOMAIN_WEB = "web"            // 联网搜索/读网页
    const val DOMAIN_FILES = "files"        // 文件产出与文件工作区（列/读/搜/改/删/移）
    const val DOMAIN_AIUI = "aiui"          // AIUI 智能体应用（生成/安装/打开/管理）
    const val DOMAIN_PHONE = "phone"        // 手机端（通讯录/拨号/闹钟/应用/状态/音量/日历）
    const val DOMAIN_RESEARCH = "research"  // 子代理委派（调研 research_subtask / 本机执行 execute_subtask）
    /**
     * 视觉域：用眼镜摄像头看真实世界（`look_at_view`）。
     *
     * 单独成域而不是塞进 [DOMAIN_GLASSES]：眼镜域是"查设备/开应用"这类**管理**能力，
     * 而这一条是"替用户看"，用户在设置页想关掉它时的心智是「别让它拍」而不是「别看眼镜状态」。
     * 也正因为独立成域，未来若要接手机相机（另一条取图源）可以落在同一个域里。
     */
    const val DOMAIN_VISION = "vision"
    /**
     * 听觉域：用眼镜远场麦克风听环境音并转成文字（`listen_ambient`，白嫖官方字幕链路）。
     *
     * 与 [DOMAIN_VISION] 同理单独成域：眼镜域是"管理"能力，这条是"替用户听"，
     * 且涉及远场麦克风（隐私敏感），用户想关掉时的心智是「别让它偷听周围」，
     * 而不是「别看眼镜状态」。域装配口径（2026-09-30 用户拍板，与视觉域一致）：
     * 进主 Agent 全量域（[SESSION_AGENT_DOMAINS] ⊇ [DOMAIN_ALL]），不进 AIUI **会话**
     * 子集（[SESSION_AIUI_DOMAINS] —— 那是代码生成场景的 token 省减，**不是安全边界**）；
     * AIUI 页面工具口（`PageScope.ALLOWED_DOMAINS`）**保持开放**：页面可以调
     * `listen_ambient` / `look_at_view`，这是有意的产品口径、不是漏网。
     * ⚠️ 历史事故：这里的注释曾写「第三方页面不该有静默开麦的能力」，与实际行为矛盾
     * （2026-09-29 闭环审计 §1 发现）；要收窄时改 PageScope 并同步 RULES §12.2 与
     * lab-runtime.md §9，别只改注释。
     */
    const val DOMAIN_HEARING = "hearing"
    /**
     * 本机执行域：在手机自己的 Linux 用户态环境（proot + Ubuntu rootfs）里跑命令。
     *
     * 单独成域而不是塞进 [DOMAIN_FILES]：它是**唯一一条"任意命令执行"**能力
     * （文件域只能列/读/搜/改/删/移），用户想关掉它时的心智是「别在我手机上随便执行命令」，
     * 而不是「别动我的文件」。独立成域也让它可以整域从某些场景里摘掉。
     *
     * ⚠️ 本域**对 AIUI 页面开放**（2026-10-01「带闸门开放」政策，见
     * `ai/approval/PageScope.ALLOWED_DOMAINS`）：曾与 screen 域一起被整域摘除
     * （判据：任意命令执行原语不该静默交给第三方页面），但摘域的真实代价是
     * AIUI 页面路径执行断链。现在的边界是**知情同意**：页面可调，每一次调用都被
     * [com.rokidlab.phone.ai.approval.PageElevatedDomainGuard] 拦下要用户确认
     * （fail-closed：问不到就拒）。
     */
    const val DOMAIN_SHELL = "shell"
    /**
     * 外部 MCP 服务器提供的工具（动态：连上 server 才知道有哪些）。
     *
     * ⚠️ 与其它域的本质区别：**这个域的工具集在运行时会变**。因此它虽然列在 [DOMAIN_ALL] 里，
     * 但 `schemasFor` 对它额外做一道「活跃性过滤」—— server 没连上时该域产出**空集**，
     * 否则模型会去调一个不存在的工具（白耗一轮，且报了错还不能重试）。
     */
    const val DOMAIN_MCP = "mcp"

    /**
     * DSH **宿主半插件**注册的工具（动态：插件运行时启动后才知道有哪些，P2 第 2 步 A，2026-12-17）。
     *
     * 与 [DOMAIN_MCP] 同构（工具集运行时变化，未运行时产出空集），但来源不同：
     * MCP 是远端 JSON-RPC server，本域是装在 proot 里由翻译器拉起（`DshHostTranslatorRuntime`）
     * 的 Node/Cordis 插件。单独成域（而不是并进 MCP）的原因：
     *  - 审批失败文案的出路不同（「设置 → MCP 服务器标为信任」对插件工具不适用）；
     *  - 设置页分类不同（用户视角这是「插件工具」而不是「外部 MCP」）；
     *  - 提示词段 / 生命周期各自跟着插件运行时走。
     */
    const val DOMAIN_DSH = "dsh"

    /**
     * 网页操作域：在手机上的可见浏览器里替用户操作真实网站（打开 → 读页面 → 点击/输入 → 滚动）。
     *
     * 单独成域而不是并进 [DOMAIN_WEB]：那个域是**无状态 HTTP**（搜索/读正文/发请求），
     * 拿到的是文本、不带登录态，也点不了按钮；本域是一个**真实 WebView 页面**，
     * 会带上用户的登录 Cookie、会在手机屏幕上显示出来。两者对用户是两件事：
     * 「查点资料」和「让它替我在某个网站上操作」。想关掉"让它自己动网页"的人，
     * 不应该连搜索一起关掉。
     *
     * ⚠️ 本域**对 AIUI 页面开放**（`PageScope.ALLOWED_DOMAINS` 自 2026-10-01 起为全域白名单，
     * shell/screen 两域改走 `PageElevatedDomainGuard` 逐次确认）——
     * 这是 2026-09-23 的明确选择，别当成漏网顺手收窄。已知后果要清楚：`browser_click` /
     * `browser_type` 的"提交类先问用户"是**提示词级**约定（[BrowserGuard]），只在有模型
     * 在中间时成立；页面走 `Lab.callTool` 直连，可以无视那句提示直接传 `confirmed=true`。
     * 之所以仍开放：页面是用户自己要来的制品（自己让模型生成的、或从商店导入的），
     * 页面内嵌"一键浏览某站"是真实需求，而"安全边界由工具 `isEnabled` 总开关负责、
     * 不做逐域摘除"是本项目对 AIUI 页面的一贯口径。
     */
    const val DOMAIN_BROWSER = "browser"

    /**
     * 屏幕操作域：用**无障碍服务**在手机真实界面上替用户操作（读屏 → 点击/输入/滑动/按键）。
     *
     * 与 [DOMAIN_BROWSER] 的区别是"操作的界面归谁"：网页域只动本 App 那个可见 WebView
     * （看得见、能拿到 DOM 编号、用户随时能接手）；本域动的是**任意 App 的界面**，
     * 靠 UI 树 + 无障碍手势，最坏情况能点开系统设置、银行 App 的任意界面。
     * 用户想关掉"让它在别的 App 里乱点"时，不该连带关掉网页操作，反之亦然 —— 所以两个域。
     *
     * ⚠️ 本域**对 AIUI 页面开放**（2026-10-01 起与 shell 域同政策，见
     * [com.rokidlab.phone.ai.approval.PageScope.ALLOWED_DOMAINS] 与
     * [com.rokidlab.phone.ai.approval.PageElevatedDomainGuard]：每次页面调用都要用户确认，
     * fail-closed）。判据是**能力形态**而不是"某个工具危险"：
     * `tap_screen` 是全表唯一的「在整台手机上注入任意触摸」原语，与 `run_shell` 同属
     * "把整机交给页面作者"的一类；页面的心智是「显示点东西」，不是"可以操作我的手机"。
     */
    const val DOMAIN_SCREEN = "screen"

    /**
     * 第三方 MCP 工具的 **wire name 前缀**：`mcp__<serverId>__<工具名>`。
     *
     * 唯一产地 —— 生成侧（`McpRegistry.wireNameOf`）与判定侧（审批闸门的拒绝文案分流、
     * 日志归因）都读这里，不要再各写一份字面量。
     *
     * ★ 为什么判定侧必须用**名字前缀**而不是查 [domainOfOrNull]：MCP 工具是**动态**注册的，
     * `dynamicProviders` 只在 server 连上时才有内容。查表会得到一个"连接断了就查不到"的结论 ——
     * 后果是拒绝文案误落到内置工具分支（用户看不到「把该 server 标为信任」这条出路），
     * 且单测环境（永远没有 server）里这条分流完全测不到。前缀是工具名的固有形状，与连接状态无关。
     */
    const val MCP_TOOL_PREFIX = "mcp__"

    /** 名字是否指向一个第三方 MCP 工具（只看形状，不依赖连接状态；见 [MCP_TOOL_PREFIX]） */
    internal fun isMcpTool(name: String): Boolean = name.startsWith(MCP_TOOL_PREFIX)

    /**
     * DSH 宿主插件工具的 **wire name 前缀**：`dsh__<pluginId>__<工具名>`。
     *
     * 与 [MCP_TOOL_PREFIX] 同样只此一处产地：生成侧（`DshHostToolRegistry.wireNameOf`）与
     * 判定侧（审批拒绝文案分流、步骤图标兜底）都读这里。
     * 为什么也按前缀判：DSH 工具同样是动态注册的（插件没启动时查表查不到），
     * 按名字形状判与运行状态无关，单测也能覆盖。
     */
    const val DSH_HOST_TOOL_PREFIX = "dsh__"

    /** 名字是否指向一个 DSH 宿主插件工具（只看形状，不依赖插件是否在运行；见 [DSH_HOST_TOOL_PREFIX]） */
    internal fun isDshHostTool(name: String): Boolean = name.startsWith(DSH_HOST_TOOL_PREFIX)

    /**
     * 自我进化产出的**自动工具**的 wire name 前缀：`auto__<能力名>`。
     *
     * 与 [MCP_TOOL_PREFIX] / [DSH_HOST_TOOL_PREFIX] 同一产地纪律：生成侧（[CapabilityForge]）
     * 与判定侧都读这里。按前缀判与"是否已注册"无关 —— 自动工具是动态注册的，
     * 没提炼过时查表查不到，但名字形状是固有属性。
     */
    const val AUTO_TOOL_PREFIX = "auto__"

    /** 名字是否指向一个自我进化产出的自动工具（只看形状；见 [AUTO_TOOL_PREFIX]） */
    internal fun isAutoTool(name: String): Boolean = name.startsWith(AUTO_TOOL_PREFIX)

    /** 全部工具域（主 Agent 默认全量装配，未来可拆出子集） */
    val DOMAIN_ALL: Set<String> = setOf(
        DOMAIN_INFO, DOMAIN_KNOWLEDGE, DOMAIN_GLASSES, DOMAIN_TIMER, DOMAIN_GOAL,
        DOMAIN_MEDIA, DOMAIN_DISPLAY, DOMAIN_WEB, DOMAIN_FILES, DOMAIN_AIUI, DOMAIN_PHONE,
        DOMAIN_RESEARCH, DOMAIN_VISION, DOMAIN_HEARING, DOMAIN_SHELL, DOMAIN_MCP, DOMAIN_DSH,
        DOMAIN_BROWSER, DOMAIN_SCREEN,
    )

    /** 主 Agent 会话（眼镜语音/手机聊天，在线模型）装配的工具域 */
    val SESSION_AGENT_DOMAINS: Set<String> = DOMAIN_ALL

    /**
     * 平台自管理工具（第⑤层宿主内置，2026-12-07）：Agent 自省/运维/会话调试类。
     *
     * ## 为什么不发给模型（大厂共识：平台能力不走模型 schema）
     *
     * 这 8 个工具是「关于 Agent 自身/平台」的管理面：自检状态、读日志、清任务、
     * 会话回放、MCP 服务器清单、主动提醒配置。留在全量 schema 的真实代价：
     *  - 每轮 ~1.5k token 的 schema 成本；
     *  - 「看见即诱导」——闲聊/任务轮模型看到 session_trace 就可能手痒去调，
     *    把管理面误当用户能力（它们描述里全是内部概念，调了也答不出用户要的东西）。
     *
     * ## 暴露口径（唯一权威表）
     *  - 普通 schema 装配（[schemasFor] 默认 / [toolMenu] / [entriesInDomain]）：**不可见**；
     *  - PTC 轮 SDK 声明段（[schemasFor] `includeManagement=true`）：guest 程序内可用；
     *  - 执行与审批（[execute] / ApprovalGate）：照常 —— 收窄的只是模型直调面，
     *    工具本体与风险闸门不变。
     *
     * ⚠️ 刻意不含 `search_past_conversations`（用户会说「我们之前聊过啥」，留模型面 +
     * 意图路由）与 `research_subtask`/`execute_subtask`（子代理编排是任务能力）。
     */
    val MANAGEMENT_ONLY_TOOLS: Set<String> = setOf(
        "get_agent_status",
        "read_recent_logs",
        "clear_agent_task",
        "list_sessions",
        "read_session",
        "session_trace",
        "list_mcp_servers",
        "manage_proactive",
    )

    /** 本地轻量会话装配的工具域：空集 —— 本地小模型背不动数十个工具 Schema，
     * 每轮全量下发只会拖慢 prefill 且小模型调用工具本就不可靠；
     * 设备/联网等能力由用户切回在线 Agent 时提供。 */
    val SESSION_LOCAL_DOMAINS: Set<String> = emptySet()

    /**
     * AIUI/代码生成会话装配的工具域：AIUI + 文件产出 + 基础信息 + 联网 + 知识库 + **shell**。
     * 模型命中 aiui-dev 技能（或开始写代码）后，主循环把 tools 从全量域切换为本子集，
     * 每轮少发十来个无关工具 Schema，显著降低 input token 与 prefill 耗时；
     * load_skill/load_skill_section 属技能伪工具，切换后由调用方单独保留。
     *
     * 为什么保留 [DOMAIN_WEB] 与 [DOMAIN_KNOWLEDGE]：页面生成常以「素材」开头 ——
     * 「把知识库里《X》做成卡片页」「照这个链接做一个页面」「页面默认显示某城市的天气」。
     * 这两个域都是**只读输入侧**能力（不写文件、不控设备），砍掉它们会让这类请求
     * 在切进子集后的下一轮突然失去素材来源，模型只能凭印象编数据；保留成本只有 4 个 Schema。
     *
     * 为什么必须含 [DOMAIN_SHELL]（2026-10-01）：系统提示的 save_code_file 准则要求
     * 「落盘后必须验证再交付——网页用 start_web_preview 确认渲染、脚本用 run_shell 跑一遍」，
     * 而这两个工具都归 shell 域。子集缺了它，代码生成刚一开场验证工具就从 Schema 里消失，
     * 验证闭环变成空头支票——模型要么调不到、要么调了报「未知工具」白耗一轮。
     * shell 域有 ApprovalGate 全套风险闸门兜底（本子集从来不是安全边界），放进子集无权限放宽。
     *
     * 为什么必须含 [DOMAIN_VISION]（2026-10-12，真机缺口）：渲染验证的最后一环是
     * **capture_screen 截屏目视确认**——真机实例（贪吃蛇白屏修复）：save_code_file 一落盘
     * 本子集生效，capture_screen 随 vision 域一起消失，模型只剩 http_request「验证」，
     * 而**白屏时 HTTP 照样 200** ⇒ 伪验证通过、白屏照旧交付。渲染问题的判据只能是人眼级
     * 的「画面非空白」，capture_screen 是子集里唯一能给出这个判据的工具（+1~2 个 Schema）。
     * 同域的 look_at_view（眼镜相机）顺带保留，生成眼镜页面时可用于实机目检。
     */
    val SESSION_AIUI_DOMAINS: Set<String> = setOf(
        DOMAIN_AIUI, DOMAIN_FILES, DOMAIN_INFO, DOMAIN_WEB, DOMAIN_KNOWLEDGE,
        DOMAIN_SHELL, DOMAIN_VISION,
    )

    /**
     * 观测域桶的**兜底域**（2026-10-15 Phase 1）：续做轮按上一轮实际用过的域装配时，
     * 恒定叠加的只读输入侧能力（问时间 / 查本地知识库）。
     *
     * 与 [SESSION_AIUI_DOMAINS] 保留 INFO/WEB/KNOWLEDGE 同源（见其注释）：成本极低
     * （个位数 Schema），但砍掉会让续做轮"顺手问个时间/翻下知识库"突然断供。
     */
    val OBSERVED_SEED_FALLBACK_DOMAINS: Set<String> = setOf(DOMAIN_INFO, DOMAIN_KNOWLEDGE)

    /**
     * 观测域桶的装配种子：上一轮**实际调用过**的工具所属的域并集 + [OBSERVED_SEED_FALLBACK_DOMAINS]。
     *
     * ## 为什么是"观测"而不是"关键词猜"
     *
     * 续做轮（「继续 / 重写 / 还是不行」，见 `ToolIntentRouter.isContinuation`）原先直接给
     * 全量工具（见 AiConversationService 续说轮豁免）。改为按**上一轮真实动过手的域**装配：
     * 数据驱动、无需维护两份域清单、比关键词分类更安全 —— 续做轮的默认预期恰恰就是
     * "上一轮那批能力"。
     *
     * ## 返回 null 的语义：调用方**必须回退全量**
     *
     * [observed] 为空（上一轮只调了伪工具如 update_plan/ask_user，`domainOfOrNull` 对其返回
     * null；或域被设置页禁用）时返回 null。调用方拿到 null ⇒ 按 [SESSION_AGENT_DOMAINS]
     * 全量装配 —— **绝不**返回"只剩兜底域"的退化结果，否则会重演"能力凭空消失"
     * （与路由子集空集兜底同款护栏）。
     *
     * 单测见 `ToolRegistryObservedSeedTest`。
     */
    internal fun observedSeedDomains(observed: Set<String>): Set<String>? {
        if (observed.isEmpty()) return null
        return observed + OBSERVED_SEED_FALLBACK_DOMAINS
    }

    /** 代码/项目文件落盘工具名（把生成的文件写入手机下载目录的对应项目文件夹） */
    const val TOOL_CODE_FILE = "save_code_file"

    /** 代码/项目文件读取工具名（读取已生成项目的当前源码，供修改/微调时参考） */
    const val TOOL_READ_CODE_FILE = "read_code_file"

    // ═══════════════════ 工具接缝（capability seam）════════════════════════
    // 每个 provider 自声明自己的工具清单（元数据 + schema + 风险档 + 文案），见 ToolEntry。
    // 下面所有"表"（toolList / SIDE_EFFECT_TOOLS / GLASSES_REQUIRED_TOOLS / 风险档 / 确认策略
    // / statusText / 确认摘要）**全部由 tools() 聚合派生**，不再手工同步。
    //   ★ 新增工具 = 在对应 provider 的 tools() 与 execute() 各加一条，不需要改本文件的任何名单。

    /**
     * 域提供者（顺序 = 工具在设置页/下发给模型时的顺序，不要随意重排）。
     *
     * ⚠️ 声明位置必须**早于** [entries]：Kotlin object 的属性初始化按文本顺序执行，
     * 把 providers 放到后面会在 entries 初始化时读到 null。
     * （2026-09-20 改为惰性派生后该约束**依然成立**：首次访问时机推迟了，
     *  但 `providers` 仍是 [allProviders] 的读取目标，位置不要下移。）
     */
    private val providers: List<com.rokidlab.phone.ai.tools.ToolProvider> = listOf(
        com.rokidlab.phone.ai.tools.InfoToolProvider,
        com.rokidlab.phone.ai.tools.ExpandDomainToolProvider,
        com.rokidlab.phone.ai.tools.KnowledgeToolProvider,
        com.rokidlab.phone.ai.tools.GlassesToolProvider,
        com.rokidlab.phone.ai.tools.TimerToolProvider,
        com.rokidlab.phone.ai.tools.GoalToolProvider,
        com.rokidlab.phone.ai.tools.MediaToolProvider,
        com.rokidlab.phone.ai.tools.DisplayToolProvider,
        com.rokidlab.phone.ai.tools.GlassHudToolProvider,
        com.rokidlab.phone.ai.tools.CustomThemeToolProvider,
        com.rokidlab.phone.ai.tools.WebToolProvider,
        com.rokidlab.phone.ai.tools.FilesToolProvider,
        com.rokidlab.phone.ai.tools.ShellToolProvider,
        com.rokidlab.phone.ai.tools.BuildApkToolProvider,
        com.rokidlab.phone.ai.tools.CreateGlassesProjectToolProvider,
        com.rokidlab.phone.ai.tools.RunToolProvider,
        com.rokidlab.phone.ai.tools.WebPreviewToolProvider,
        com.rokidlab.phone.ai.tools.ScriptToolProvider,
        com.rokidlab.phone.ai.tools.FfmpegToolProvider,
        com.rokidlab.phone.ai.tools.GlassesRecordToolProvider,
        com.rokidlab.phone.ai.tools.AiuiToolProvider,
        com.rokidlab.phone.ai.tools.PhoneToolProvider,
        com.rokidlab.phone.ai.tools.StatusToolProvider,
        com.rokidlab.phone.ai.tools.SubagentToolProvider,
        com.rokidlab.phone.ai.tools.VisionToolProvider,
        com.rokidlab.phone.ai.tools.MotionToolProvider,
        com.rokidlab.phone.ai.tools.PhoneImuToolProvider,
        com.rokidlab.phone.ai.tools.HearingToolProvider,
        com.rokidlab.phone.ai.tools.BrowserToolProvider,
        com.rokidlab.phone.ai.tools.ScreenOpToolProvider,
        com.rokidlab.phone.ai.tools.DshPluginToolProvider,
    )

    // ═══════════════════ 动态提供者（MCP / DSH 宿主插件）════════════════════════
    /** 动态 provider 的来源键：MCP server（[McpRegistry] 发布） */
    internal const val DYNAMIC_SOURCE_MCP = "mcp"
    /** 动态 provider 的来源键：DSH 宿主插件（[com.rokidlab.phone.ai.dsh.DshHostToolRegistry] 发布） */
    internal const val DYNAMIC_SOURCE_DSH = "dsh"
    /** 动态 provider 的来源键：自我进化产出的自动工具（[AutoToolRuntime.publish] 发布） */
    internal const val DYNAMIC_SOURCE_AUTO = "auto"

    /**
     * **运行时**才知道工具清单的 provider，按**来源键**分开存放。
     *
     * 为什么不直接塞进 [providers]：那个列表是编译期常量，而 MCP/DSH 的工具要 server 连上或
     * 插件运行时起来才存在。由各自注册表在工具集变化时调用 [setDynamicProviders] 按来源更新。
     *
     * ⚠️ 2026-12-17（P2 第 2 步 A）从「单个 List 整表覆盖」改成「按来源键的 Map」：
     * 之前只有 MCP 一个调用方，MCP 发布时直接 `dynamicProviders = listOf(McpToolProvider)`；
     * 再接入 DSH 时如果仍整表覆盖，后发布的一方会把先发布的那批工具**静默清空**
     * （表现为「配好 MCP，启动插件后 MCP 工具全没了」，且不报错）。
     * 用 `@Volatile` + 写时复制（LinkedHashMap 保序）保证读者永远看到一致快照、顺序稳定。
     */
    @Volatile
    private var dynamicProviders: Map<String, List<com.rokidlab.phone.ai.tools.ToolProvider>> = emptyMap()

    /** 静态 + 动态 provider 的全集（**唯一的工具来源**） */
    internal val allProviders: List<com.rokidlab.phone.ai.tools.ToolProvider>
        get() = providers + dynamicProviders.values.flatten()

    /**
     * 工具集版本号：任何一次 [refreshTools] 都 +1，用于使 [derivedCache] 与 [schemaCache] 失效。
     *
     * ⚠️ 这是「动态工具集」能正确工作的**唯一支点**。尤其是 [schemaCache]：它原本只以 `domains`
     * 为 key，若不带版本，MCP 工具连上后 schema 会一直命中旧缓存 —— 表现为
     * 「设置页看得见新工具，模型却永远不调」，且**不报错**
     * （与 `list_glasses_apps` 被正则区间静默删掉是同一类事故）。
     */
    @Volatile
    private var tableVersion: Int = 0

    /**
     * 派生视图缓存（版本相等即复用）。
     *
     * 为什么需要缓存而不是每次现算：[entries] / [entryByName] 被设置页、风险闸门、子代理、
     * AIUI 网关在**每轮对话**里反复读取，现算会让 `flatMap { it.tools() }` 每次重组都跑一遍。
     * 静态工具场景下，版本不变 ⇒ 等价于改造前的「只算一次」。
     *
     * 2026-10-18 审计修（M14）：[toolList] / [SIDE_EFFECT_TOOLS] / [GLASSES_REQUIRED_TOOLS] /
     * [pageCallableToolNames] 四个**热派生表**一并并入本缓存 —— 它们此前都是 `get()` 全量
     * 现算，而审批链（`ToolGuard.requiresGlasses` / `PageScope.domainOf`）与每轮装配
     * （`schemasFor`）反复读：每轮对话叠加每次工具执行约 3–6 次 × 全量工具重建，
     * 纯浪费的对象分配。并入后**零行为变化**（版本号本就该在 entries 变更 / MCP 上报时
     * bump，见 [refreshTools]）。
     * ⚠️ **enabled 快照刻意不缓存**：设置页开关不 bump 版本，缓存它会踩
     * 「关了却还发给模型」——开关仍由 [schemasFor] 每轮读 prefs 校验。
     */
    private class DerivedTables(
        val version: Int,
        val entries: List<com.rokidlab.phone.ai.tools.ToolEntry>,
        val byName: Map<String, com.rokidlab.phone.ai.tools.ToolEntry>,
        val toolList: List<ToolMeta>,
        val sideEffectTools: Set<String>,
        val glassesRequiredTools: Set<String>,
        val pageCallableToolNames: Set<String>,
        /**
         * 全量目录的 schema 形状问题（空 = 全部合规）。
         *
         * 为什么挂在派生表上而不是每次现算：派生表本身就以 [tableVersion] 为键缓存，
         * 校验全量目录（~110 个工具的 JSON 遍历）跟着同一生命周期正好 —— 工具集没变
         * 就复用上次结论，MCP 连上/刷新（版本 bump）时自动重验。
         * 校验器是纯函数（[com.rokidlab.phone.ai.ToolSchemaValidator]），无 Android 依赖，
         * 因此单测里也能全量跑（见 `ToolSchemaStrictnessTest` 的「全部工具 schema 通过严格校验」）。
         */
        val schemaProblems: List<String>,
    )

    @Volatile
    private var derivedCache: DerivedTables? = null

    private fun derived(): DerivedTables =
        derivedCache?.takeIf { it.version == tableVersion } ?: run {
            val list = allProviders.flatMap { it.tools() }
            DerivedTables(
                version = tableVersion,
                entries = list,
                byName = list.associateBy { it.name },
                toolList = list.map { it.toMeta() },
                sideEffectTools = list.filter { it.sideEffect }.mapTo(HashSet()) { it.name },
                glassesRequiredTools = list.filter { it.requiresGlasses }.mapTo(HashSet()) { it.name },
                pageCallableToolNames = list.filterNot { it.hidden && !it.pageOnly }
                    .mapTo(HashSet()) { it.name },
                // ★ 注册期 schema 断言（2026-10-23，对齐 DSH `register()` 里的
                //   `assertSupportedJsonSchema`）：工具集每次（重）建时对**全量目录**做形状校验。
                //   服务端对 parameters 是严格 JSON Schema 校验且失败是整请求级 ——
                //   一个嵌套节点写错 ⇒ 整个请求 400、所有工具一起失效（2026-09-15 真机事故）。
                //   原先只有 AiConversationService 首次装配时校验**当轮子集**，三层降载下
                //   首轮多半是纯聊天 ⇒ 大多数工具的 schema 整个进程里都不会被自检到。
                schemaProblems = com.rokidlab.phone.ai.ToolSchemaValidator.validateAll(
                    list.map { it.name to it.schema },
                ),
            ).also { derivedCache = it }
        }

    /**
     * 工具集发生变化后调用（MCP server 连上/断开/工具清单刷新）。
     *
     * 调用方**必须**在改完动态 provider 之后再调，否则派生表与 [schemaCache] 都还是旧的。
     * 刻意收成内部方法：只有本包内的注册表该动它。
     */
    internal fun refreshTools() {
        tableVersion++
        // ★ 顺手清掉旧版本的 schema 缓存（2026-10-17 审计修，资源不变量）：
        //   [schemaCache] 以 (domains, tableVersion) 为 key，版本一变旧条目就永远命不中了，
        //   但不清的话它们**永远留在 map 里** —— MCP server 断连重连/工具清单刷新一次
        //   就多一批（每批是整套 Schema 的 JSONObject，可能好几 MB）。
        //   server 抖动重连几次就能把内存吃掉一大块，且没有任何上限兜底。
        //   clear 是安全的：下一次 schemasFor 按新版本重建（构建成本一次性）。
        schemaCache.clear()
    }

    /**
     * 注册/替换**某一来源**的动态 provider（[source] 见 [DYNAMIC_SOURCE_MCP] / [DYNAMIC_SOURCE_DSH]）。
     *
     * 只替换该来源自己的槽位，其它来源的 provider 原样保留（见 [dynamicProviders] 的说明）。
     * 传空列表 = 该来源下线（等价于注销）。内部已调用 [refreshTools]，调用方不必再调一次。
     */
    internal fun setDynamicProviders(source: String, list: List<com.rokidlab.phone.ai.tools.ToolProvider>) {
        val next = LinkedHashMap(dynamicProviders)
        if (list.isEmpty()) next.remove(source) else next[source] = list
        dynamicProviders = next
        refreshTools()
    }

    /**
     * 全部工具声明（**唯一登记处的聚合结果**）。
     *
     * 这张表就是原来 `toolList` + 5 张手工名单的合并体：任何一处不一致都**不再可能发生**，
     * 因为六张表都由它派生 —— 结构上排除了「漏登记 → 功能静默失效」这类事故
     * （`list_glasses_apps` 曾被正则区间替换静默删掉，编译通过、单测全绿）。
     *
     * 改造（2026-09-20）：由 `val`（object 初始化时算一次）改为**惰性派生**，
     * 以容纳运行时才知道的 MCP 工具。**对外类型不变，调用方零改动**。
     */
    private val entries: List<com.rokidlab.phone.ai.tools.ToolEntry>
        get() = derived().entries

    /** name → 声明（schema / 风险档 / 文案的唯一检索口） */
    private val entryByName: Map<String, com.rokidlab.phone.ai.tools.ToolEntry>
        get() = derived().byName

    /** 供 [ToolRiskMap] 审计用：全部工具名（内部使用，不暴露给业务） */
    internal fun allToolNames(): List<String> = entries.map { it.name }

    /**
     * 域 → 域内工具条目（P1-2 expand_domain 的域目录/展开用，2026-11-30）。
     * 含动态 provider —— 展开结果以**当前连接状态**为准（与 schemasFor 同一判据：
     * 设置页禁用的工具不会被展开进来，因为 schemasFor 每轮读 prefs 校验）。
     */
    internal fun entriesInDomain(group: String): List<com.rokidlab.phone.ai.tools.ToolEntry> =
        entries.filter { it.group == group && it.name !in MANAGEMENT_ONLY_TOOLS }

    /**
     * 全量目录（静态 provider + MCP 动态 provider）的 schema 形状问题（空 = 全部合规）。
     *
     * 存在理由（对齐 DSH 的注册期断言）：让「哪个工具的 schema 写错了」有一个
     * **不依赖当轮装配**的权威答案。消费方两处：
     *  - `AiConversationService.auditToolSchemas`：写进 App 内日志面板（用户可自查）；
     *  - `ToolSchemaStrictnessTest`：构建期对静态全量目录 fail-loud（写错即红）；
     *    本方法额外覆盖它够不着的**MCP 动态工具**（运行时才知道，只能运行期兜底）。
     * ⚠️ 只读、无副作用；结果随工具集版本缓存（MCP 刷新自动重验）。
     */
    internal fun schemaProblems(): List<String> = derived().schemaProblems

    /** 供 [ToolRiskMap] 取风险档：结构上必然有值（除非名字不在表里） */
    internal fun riskOfOrNull(name: String): ToolRisk? = entryByName[name]?.risk

    /**
     * 取工具的**确认降级策略**（问不到用户时放行还是拒绝）。
     *
     * 查不到名字（伪工具 / 模型幻觉 / 已下线的工具）一律 [ToolConfirmPolicy.BLOCK] ——
     * 与 [ToolRiskMap.riskOf] 的"未知即最保守"同一条原则。
     * 伪工具不受影响：它们全是只读或本机档，`RiskApprovalGuard` 根本不会为它们产生 Ask。
     */
    internal fun confirmPolicyOf(name: String): ToolConfirmPolicy =
        entryByName[name]?.confirmPolicy ?: ToolConfirmPolicy.BLOCK

    /**
     * 取工具所属域（未知名返回 null）。
     *
     * ⚠️ 唯一产地：调用方不要再自己 `toolList.firstOrNull { … }?.group` ——
     * 那会每次构造整张 `toolList`（MCP 工具是运行时动态的，构造有成本），
     * 且"域从哪来"会分叉成两份实现。
     */
    internal fun domainOfOrNull(name: String): String? = entryByName[name]?.group

    /**
     * 取工具结果的内容信任级别（注入隔离用）。
     *
     * 查不到名字（伪工具/未知工具）一律按 [ToolContentTrust.TRUSTED]：
     * 伪工具（update_plan / manage_memory / load_skill…）的产出是本地确定性文本，
     * 未知工具根本不会被执行，二者都没有包装必要。
     */
    internal fun contentTrustOf(name: String): ToolContentTrust =
        entryByName[name]?.contentTrust ?: ToolContentTrust.TRUSTED

    /**
     * 取工具的**过程卡展示契约**（P1-5），供 `AgentStep.tool()` 装配过程行。
     *
     * 把"过程卡该显示什么"从 UI 侧的硬编码工具名表搬到工具自己的声明里：
     * 新增内容类/命令类工具时只需在 provider 的 `ToolEntry.presentation` 写一条，
     * 不再需要改 `AgentStep` 的白名单。
     *
     * 查不到声明时由 [ToolPresentation.resolve] 走兼容兜底（旧 4 张表的等价语义），
     * 保证运行时 MCP 工具、伪工具、尚未迁移的工具行为逐字节不变。
     */
    internal fun presentationOf(name: String): ToolPresentation =
        ToolPresentation.resolve(name, entryByName[name]?.presentation)

    /**
     * 伪工具的显示名（唯一产地）。
     *
     * 伪工具没有 [com.rokidlab.phone.ai.tools.ToolEntry]（它们不进 [entries]），
     * 但**会出现在聊天的「过程」时间线**。少了这条兜底，过程卡片会把它们渲染成
     * `install_skill` 这种标识符 —— 与静态工具刚刚统一好的"设置页里那个名字"再次分叉。
     */
    private val PSEUDO_DISPLAY_RES: Map<String, Int> = mapOf(
        com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME to R.string.ai_tool_load_skill_name,
        com.rokidlab.phone.ai.SkillRegistry.TOOL_NAME_SECTION to R.string.ai_tool_load_skill_section_name,
        com.rokidlab.phone.ai.SkillRegistry.TOOL_INSTALL to R.string.ai_tool_install_skill_name,
        com.rokidlab.phone.ai.SkillRegistry.TOOL_LIST to R.string.ai_tool_list_skills_name,
        com.rokidlab.phone.ai.SkillRegistry.TOOL_DELETE to R.string.ai_tool_delete_skill_name,
        com.rokidlab.phone.ai.AgentPlan.TOOL_NAME to R.string.ai_tool_update_plan_name,
        com.rokidlab.phone.ai.AskUser.TOOL_NAME to R.string.ai_tool_ask_user_name,
        com.rokidlab.phone.ai.LongTermMemoryManager.TOOL_NAME to R.string.ai_tool_manage_memory_name,
        // run_code（4b-2，PTC 唯一具名工具）：过程卡片显示名（否则渲染 wire name）
        com.rokidlab.phone.ai.ptc.PtcRunCode.RUN_CODE_NAME to R.string.ai_tool_run_code_name,
        // forge_capability（自我进化统一入口）：过程卡片显示名
        com.rokidlab.phone.ai.CapabilityForge.TOOL_NAME to R.string.ai_tool_forge_capability_name,
        // apply_workflow_template（进化 P1）/ suggest_prompt_patch（进化 P2）：过程卡片显示名
        com.rokidlab.phone.ai.WorkflowTemplateStore.TOOL_APPLY to R.string.ai_tool_apply_workflow_template_name,
        com.rokidlab.phone.ai.PromptPatch.TOOL_NAME to R.string.ai_tool_suggest_prompt_patch_name,
    )

    /**
     * [PSEUDO_DISPLAY_RES] 的键集合（仅供测试钉覆盖用）。
     *
     * 2026-10-18 审计修：`ask_user`（2026-10-12 新增的伪工具）漏登记显示名，
     * 过程卡片会把它的 wire name 直接渲染给用户。本访问器让单测能断言
     * 「[com.rokidlab.phone.ai.approval.PseudoTools.names] 全部有显示资源」——
     * 没有它，这条不变式只能靠人眼review（而它已经漏过一次）。
     */
    internal fun pseudoDisplayResNames(): Set<String> = PSEUDO_DISPLAY_RES.keys

    /**
     * 模型实际调用的 wire name → **面向用户的显示名**（就是工具设置页里那一套名字）。
     * 查不到时**原样回退**，绝不返回空串。
     *
     * 为什么需要它：聊天窗口的「过程」卡片原先直接渲染 `AgentStep.title`（= wire name），
     * 于是用户看到的是 `get_current_time`、`mcp__7f3a9c__baidu_image_search` 这种标识符，
     * 与他在设置页里见过（静态工具）或自己填过（MCP 服务器名）的名字**对不上**。
     *
     * 为什么放在这里而不是 UI 层自己查：取值必须**只有一处**，理由同
     * [ToolMeta.displayName] —— 调用点自己写 `dynamicName ?: getString(...)` 的话，
     * 漏一处就会显示成某个无关的资源名，而且**不报错**。
     *
     * ⚠️ 本函数**只用于渲染**：落盘的 `AgentStep.title` 必须继续是 wire name —— 那是
     * 排查时与日志对得上的标识符。也因此，历史消息**无需迁移**就会跟着显示成友好名。
     *
     * @param name 模型发来的工具名（也可传任意字符串：查不到即原样返回）
     */
    internal fun displayNameOf(name: String, ctx: Context): String =
        entryByName[name]?.displayName(ctx)
            ?: PSEUDO_DISPLAY_RES[name]?.let { ctx.getString(it) }
            ?: name

    /**
     * 确认摘要：查 [com.rokidlab.phone.ai.tools.ToolEntry.summarize]，未声明走兜底。
     *
     * 兜底**只返回工具名**（如 `send_sms`），不拼中文前缀：本函数在纯函数判定链里
     * （两个 ToolGuard 调用，[ToolCallContext] 刻意不带 Context 以便 JVM 单测），
     * 拿不到 Context 走 strings 资源。硬编码中文会让英文环境漏中文；直接用工具名
     * 语言无关，也对齐大厂确认框的做法（Claude 显示 `Bash` / `Write` / `Edit`）。
     */
    internal fun summarizeToolCall(name: String, args: JSONObject): String =
        entryByName[name]?.summarize?.invoke(args) ?: name

    /**
     * ADB 工具串行锁：ADB 工具共享同一常驻 client（app.cxrL.getAdbShellClient()），
     * 不随单次工具调用断开（避免高频重建隧道），故并发执行必须串行走同一条连接。
     * Agent 工具循环并发执行 toolCalls 时，ADB 类工具通过此锁串行，非 ADB 工具仍真并发。
     */
    internal val adbLock = Any()

    /**
     * 带副作用的工具（拨号/短信/日历/安装/打开应用/音量/定时等）：失败不重试。
     * 隧道瞬断的典型形态是「命令已送达、回执丢失」，重试此类工具 = 重复拨号/重复建日程等
     * 不可逆副作用。失败如实回报给模型，由 LLM 结合上下文决定是否重来。
     * 只读/查询/文件读写等幂等工具不在此集合，允许瞬时失败重试一次。
     *
     * 现在由 [ToolEntry.sideEffect] 派生（登记处 = 各 provider 的 tools()）。
     *
     * ⚠️ 必须是 `get()` 而不能是 `val`：MCP 工具会在运行时报到，
     * 用 `val` 会在 object 初始化时就把集合固定住，之后新增的工具永远进不来。
     * （2026-10-18 起由 [derived] 按版本缓存，版本不变时等价于只算一次。）
     */
    val SIDE_EFFECT_TOOLS: Set<String>
        get() = derived().sideEffectTools

    /**
     * 设置页的**用户视角**分类（与内部 [group] 域不是一回事：域是装配用的，分类是给人看的）。
     * 例如 `show_image` 在 display 域、`show_lyrics` 在 media 域，但对用户都属「音乐与图片」。
     */
    enum class ToolCategory(val labelRes: Int) {
        GLASSES(R.string.ai_tool_cat_glasses),
        PHONE(R.string.ai_tool_cat_phone),
        INFO_WEB(R.string.ai_tool_cat_info_web),
        MEDIA(R.string.ai_tool_cat_media),
        TIMER(R.string.ai_tool_cat_timer),
        /**
         * 目标管理（立长期目标、推进步骤、定期回访）。
         *
         * 位置紧跟 [TIMER] 之后：两者都是「时间线上未来要做的事」，但定时是响一次、
         * 目标是盯一路 —— 分开分类，用户想关「让它问我目标进展」时不必连带关定时。
         */
        GOAL(R.string.ai_tool_cat_goal),
        AIUI(R.string.ai_tool_cat_aiui),
        FILES(R.string.ai_tool_cat_files),
        /**
         * 本机执行（在手机自己的 Linux 容器里跑命令）。
         *
         * 位置紧跟 [FILES] 之后：两者都作用于"这台机器上的数据"，阅读顺序上连着；
         * 也远离 [SYSTEM]（那是设置页不展示的内部工具），语义上不混。
         */
        SHELL(R.string.ai_tool_cat_shell),
        /**
         * 外部 MCP 服务器提供的工具。
         *
         * 位置在 [FILES] 之后、[SYSTEM] 之前 —— **枚举声明顺序 = 设置页分组顺序**，
         * 放在中间会让用户在「文件」与「系统」之间看到它，符合"由本地能力 → 外部能力"的阅读顺序。
         */
        MCP(R.string.ai_tool_cat_mcp),
        /**
         * DSH 宿主插件提供的工具（`dsh__<pluginId>__<工具名>`，P2 第 2 步 A）。
         *
         * 紧跟 [MCP] 之后、同为「外部作者的动态工具」；单独分类而不是并进 MCP：
         * 用户心智里一个是「外部服务器」，一个是「装在本机的插件」。
         * 首次出现时同样默认关闭（[ensureDisabledByDefault]），开启后调用仍走外部副作用确认闸门。
         */
        DSH(R.string.ai_tool_cat_dsh),
        /**
         * 网页操作（在手机可见浏览器里替用户操作真实网站）。
         *
         * 位置紧跟 [MCP] 之后：用户视角上它与「信息与联网」同属"跟外面的世界打交道"，
         * 但比 MCP 更常被普通用户碰到，所以排在 [SYSTEM] 之前、且**不并进 [INFO_WEB]**
         * —— 搜索是"查"，这里是"替你在网页上动手"，关掉其中一个不该连带另一个。
         */
        BROWSER(R.string.ai_tool_cat_browser),
        /**
         * 屏幕操作（用无障碍在手机任意界面上替用户操作）。
         *
         * 紧随 [BROWSER] 之后：两者对用户都是"替我在屏幕上动手"，放在相邻位置便于对照
         * —— 但**不并成一个分类**：一个是本 App 内的可见网页，一个是整台手机，
         * 想关掉其中一个的人不该连带关掉另一个。
         */
        SCREEN(R.string.ai_tool_cat_screen),
        /** 系统性/内部工具（自检、日志、任务续做记账等），设置页不展示 */
        SYSTEM(R.string.ai_tool_cat_system),
    }

    /** 由内部域推导默认分类；少数需要「按用户意图归类」的工具在条目上显式覆盖 */
    private fun categoryOfGroup(group: String): ToolCategory = when (group) {
        DOMAIN_GLASSES -> ToolCategory.GLASSES
        DOMAIN_PHONE -> ToolCategory.PHONE
        DOMAIN_TIMER -> ToolCategory.TIMER
        DOMAIN_GOAL -> ToolCategory.GOAL
        DOMAIN_MEDIA, DOMAIN_DISPLAY -> ToolCategory.MEDIA
        DOMAIN_AIUI -> ToolCategory.AIUI
        DOMAIN_FILES -> ToolCategory.FILES
        DOMAIN_SHELL -> ToolCategory.SHELL
        DOMAIN_MCP -> ToolCategory.MCP
        DOMAIN_DSH -> ToolCategory.DSH
        DOMAIN_BROWSER -> ToolCategory.BROWSER
        DOMAIN_SCREEN -> ToolCategory.SCREEN
        // info / web / knowledge 对用户都是「查信息」
        else -> ToolCategory.INFO_WEB
    }

    /** 工具元数据（设置页展示用，名称/描述走多语言资源；group 用于按会话装配） */
    data class ToolMeta(
        val name: String,
        val group: String,
        val displayNameRes: Int,
        val descriptionRes: Int,
        /**
         * 动态显示名（MCP 等运行时发现的工具）；null = 走资源 ID [displayNameRes]。
         *
         * 取值一律走 [displayName]，不要在调用点自己写 `dynamicName ?: getString(...)` ——
         * 漏一处就会出现"设置页显示成某个无关资源名"的怪现象，而且不报错。
         */
        val dynamicName: String? = null,
        /** 动态描述；null = 走资源 ID [descriptionRes]。取值走 [description] */
        val dynamicDescription: String? = null,
        /** 设置页分类（用户视角）；默认由 [group] 推导 */
        val category: ToolCategory = categoryOfGroup(group),
        /**
         * 系统性/内部工具：设置页**不展示**，但仍会正常下发给模型、也仍可被调用。
         *
         * 为什么只隐藏 UI 而不摘掉工具：这些能力（自检 / 读日志 / 放弃任务记录）
         * 是模型自己判断该用时才用的**内部机制**，不是让用户逐项开关的「能力」——
         * 摆进设置页只会让用户困惑「这个关了会怎样」，且它默认开启、几乎没人会去关。
         * ⚠️ 「给 AIUI 页面取封面」的 `get_cover_image` 曾在本名单里，2026-10-15 起
         * 改标 [pageOnly]（它的返回形态对主模型有害无益，见 [pageOnly] 文档）。
         */
        val hidden: Boolean = false,
        /**
         * true = **不进主模型 Schema 与工具菜单**，仅供 AIUI 页面调用
         * （执行路径与能力发现不受影响，见 [com.rokidlab.phone.ai.tools.ToolEntry.pageOnly]）。
         */
        val pageOnly: Boolean = false,
    ) {
        /**
         * 设置页显示名：**动态优先、资源兜底**。
         *
         * 静态工具的 [dynamicName] 恒为 null ⇒ 等价于原来的 `ctx.getString(displayNameRes)`，行为不变。
         */
        fun displayName(ctx: Context): String = dynamicName ?: ctx.getString(displayNameRes)

        /** 设置页描述：动态优先、资源兜底（同 [displayName]） */
        fun description(ctx: Context): String = dynamicDescription ?: ctx.getString(descriptionRes)
    }

    /** 设置页要展示的工具（按分类分组前先过滤掉系统性工具） */
    val visibleTools: List<ToolMeta> get() = toolList.filterNot { it.hidden }

    /**
     * 「AIUI 页面可调用」的工具名集合（2026-10-17 审计修，页面路径**唯一口径**）。
     *
     * 判据 = `!(hidden && !pageOnly)`，三个来源都必须用它：
     *  - `PageScope.pageVisibleTools`（调用准入）：此前返回**全量** toolList，
     *    页面对清单里看不见的自诊断/日志/任务清除工具照样调得动 ——
     *    准入比发现更宽，hidden 对页面形同虚设；
     *  - `ToolGateway.listAllowed`（能力发现）：与此同源后不再各自维护过滤条件。
     *
     * 为什么不能直接过滤 hidden：`get_cover_image` 是 `hidden + pageOnly` ——
     * hidden 管的是"不进设置页/不进主模型 Schema"，pageOnly 才是"专为页面而生"，
     * 一刀切会把播放器页面的取封面链路砍断。真正的"页面没资格调"的是
     * **hidden 且非 pageOnly** 的自我认知工具（自诊断/日志/任务清除）。
     */
    val pageCallableToolNames: Set<String>
        get() = derived().pageCallableToolNames

    /**
     * **必须有眼镜端在线才能真正完成**的工具（乐奇聊天「本机模式」的排除名单）。
     *
     * 为什么单独列一张表而不是直接按域切：需要眼镜的工具**跨了多个域** ——
     * `glasses` 域 7 个（全部要）、`aiui` 域 3 个（生成/装/开 AIUI 应用都要落到眼镜上）、
     * `media` 域 2 个（`stop_tts` 与 `show_lyrics`，都要下行眼镜）、motion 域 4 个
     * （IMU 规则与头动判定都吃眼镜传感器）、vision / hearing 各 1 个（拍照/听音同理）。
     * 按域切要么漏要么多（media 整域摘掉会连 control_music 一起没掉）。
     * 因此**显式登记**在工具自己的声明上（而不是按域推导）。
     *
     * ⚠️ 具体名单会随工具增删变化，**不要在这里维护数字**——数字只出现在注释里就会漂移
     * （2026-10-17 二轮审计：本注释与实际名单已漂移过一次）。权威口径永远是
     * `entries.filter { it.requiresGlasses }`（登记处 = 各 provider 的 tools()），
     * 「要眼镜」这件事**跟着工具定义走**，改名/新增时会一起被带上，不会漏。
     *
     * ⚠️ 判定口径是「**没有眼镜就做不成**」，不是「和眼镜有关」。以下**故意不在名单里**，
     * 因为它们在手机侧独立完成、且眼镜不可用时已优雅降级（摘掉反而白白损失能力）：
     *  - `show_image`：先把图片放进手机对话气泡，再**尽力**镜像到眼镜悬浮层，
     *    眼镜不在时如实回「已在手机端显示图片；眼镜端未连接…」（见 DisplayToolProvider）。
     *  - `control_music`（媒体控制）：本地 `MusicPlayerController` 播放，不依赖眼镜。
     *  - `get_now_playing` / `get_cover_image`：读手机侧 MediaSession、在手机侧下载封面。
     *  - `save_code_file` / `read_code_file`：读写手机本地项目文件，离线可写代码。
     *
     * ⚠️ 同样必须是 `get()`（理由见 [SIDE_EFFECT_TOOLS]；2026-10-18 起由 [derived] 按版本缓存）。
     */
    val GLASSES_REQUIRED_TOOLS: Set<String>
        get() = derived().glassesRequiredTools

    /** 取 Schema 里的工具名（`{"function":{"name":…}}`）。解析失败返回空串（调用方按「不在名单」处理）。 */
    private fun functionNameOf(schema: JSONObject): String =
        runCatching { schema.optJSONObject("function")?.optString("name").orEmpty() }.getOrDefault("")

    /**
     * Schema 列表 → 工具名集合。
     *
     * 这是**装配侧的唯一投影**：`AiConversationService` 把它连同工具清单一并交给
     * `OpenAiService.buildSystemMessage`，让系统提示里那些"可选能力"条款
     * （update_plan / manage_memory / 技能三件套 …）按**真实下发的**工具做闸门 ——
     * 静态说明与动态 schema 必须同源，否则模型会照着提示去调一个没下发的工具
     * （无人值守下更糟：白耗一轮 + 拿到一句"被安全策略拦截"）。
     */
    internal fun namesOf(schemas: List<JSONObject>): Set<String> =
        schemas.mapNotNull { functionNameOf(it).takeIf { n -> n.isNotEmpty() } }.toSet()

    /**
     * 单个 Schema → 工具名（[namesOf] 的单数版）。解析失败 / 名为空返回 **null**。
     *
     * ⚠️ 别用 `namesOf(listOf(schema)).firstOrNull()` 代替：那样每次调用要建
     * 1 个单元素 List + 1 个 mapNotNull 结果 List + 1 个 LinkedHashSet，
     * 再把除首个外的全丢掉。装配侧是**每轮必经**的热路径（全部工具 × 3 处，
     * 具体数以 `scripts/check_tool_wiring.py` 为准 —— 本条注释曾把「103 个」
     * 从 v4.3 一路带到 v4.7 而实际已是 112+，别再写死数字），
     * 纯浪费几百次临时对象分配。
     */
    internal fun nameOf(schema: JSONObject): String? =
        functionNameOf(schema).takeIf { it.isNotEmpty() }

    /** 全部工具（含已禁用），按声明顺序。⚠️ 必须是 `get()`：MCP 工具会在运行时报到
     * （2026-10-18 起由 [derived] 按版本缓存，热路径不再每次重建全量 ToolMeta） */
    val toolList: List<ToolMeta>
        get() = derived().toolList

    /**
     * 声明 → 设置页元数据。
     *
     * [ToolMeta] 这个类型**刻意保留不动**：设置页（ToolsManagePage）、AIUI 工具网关（ToolGateway）、
     * 技能白名单（SkillRegistry）都只认它。接缝化只改"数据从哪来"，不改"长什么样"，
     * 这样调用方零改动、可以分步迁移。
     */
    private fun com.rokidlab.phone.ai.tools.ToolEntry.toMeta(): ToolMeta = ToolMeta(
        name = name,
        group = group,
        displayNameRes = displayNameRes,
        descriptionRes = descriptionRes,
        dynamicName = dynamicName,
        dynamicDescription = dynamicDescription,
        category = category ?: categoryOfGroup(group),
        hidden = hidden,
        pageOnly = pageOnly,
    )

    /** 已知 AIUI agent（眼镜端 PACKAGE_INDEX 已安装的 .aix 智能体应用），供 open_aiui_app 匹配 */
    data class AiuiAgentDef(
        val name: String,
        val agentId: String,
        val nativeVersion: String = "0.0.74",
        val pageName: String = "pages/index/index",
        /**
         * 该 agent 的 .aix 已直传眼镜 cxr 目录（device-protected
         * files/aiui/package/cxr/<agentId>.aix）。为 true 时打开走
         * Sys_AIUI_Start 直启（不依赖 AgentStore），为 false 时走旧的
         * Ai_RenderPayload（需眼镜 AgentStore 已安装该包）。
         */
        val aixOnGlasses: Boolean = false,
    )

    /**
     * 最近一次打开 AIUI 用的是哪条**宿主链路**。
     *
     * 关闭时必须知道这个：两条链路对应两个完全不同的关闭命令 ——
     * [LOCAL_HOST] → `closeAiuiHost()`（关 RokidLink 里渲染 .aix 的 AiuiLinkActivity），
     * [OFFICIAL] → `Sys_AIUI_Stop`（关眼镜系统渲染层），
     * [PHONE_HOST] → 收掉手机对话里的演示浮层（跟眼镜没关系）。
     * ⚠️ 不能靠"本地有没有这个 .aix"反推：对话生成的包**本地一定有** .aix，
     * 但它完全可能是走官方渲染层打开的（比如用户紧接着打开了另一个官方智能体）——
     * 反推会发错命令，表现为"说了关掉，眼镜上还亮着"。
     */
    internal enum class AiuiHost {
        /** 自托管宿主：.aix 推给 RokidLink 的 AiuiLinkActivity 渲染（对话生成 / 本地上传的包） */
        LOCAL_HOST,

        /** 眼镜官方渲染层：Sys_AIUI_Start / Ai_RenderPayload */
        OFFICIAL,

        /** 手机端演示宿主：.aix 在本机 WebView 里渲染（对话内浮层 / 全屏操作页） */
        PHONE_HOST,
    }

    /** 最近一次成功下发打开（Sys_AIUI_Start）的 agentId，供 stop_aiui_app 不带名称时作占位/日志 */
    @Volatile
    internal var lastStartedAiuiAgentId: String? = null

    /** 最近一次成功打开的宿主链路；null = 本进程还没打开过（App 重启后的兜底见 stop_aiui_app） */
    @Volatile
    internal var lastStartedAiuiHost: AiuiHost? = null

    /** 当前可打开的 AIUI agent 列表（统一由 [AiuiAppRegistry] 持久化事实源派生，含迁移记录） */
    fun aiuiAgents(context: Context): List<AiuiAgentDef> =
        AiuiAppRegistry.list(context).map { it.toAgentDef() }

    /** 运行时注册一个 agent（委托 [AiuiAppRegistry] 持久化）。生成安装/上传成功后调用 */
    fun registerAiuiAgent(context: Context, agent: AiuiAgentDef) {
        AiuiAppRegistry.upsert(
            context,
            AiuiAppRegistry.AiuiAppRecord(
                appName = agent.name,
                agentId = agent.agentId,
                pageName = agent.pageName,
                nativeVersion = agent.nativeVersion,
                origin = AiuiAppRegistry.ORIGIN_LEGACY,
                aixOnGlasses = agent.aixOnGlasses,
            ),
        )
    }

    /** AiuiAppRecord → open_aiui_app 使用的 AgentDef */
    private fun AiuiAppRegistry.AiuiAppRecord.toAgentDef() = AiuiAgentDef(
        name = appName,
        agentId = agentId,
        nativeVersion = nativeVersion,
        pageName = pageName,
        aixOnGlasses = aixOnGlasses,
    )

    /** 工具开关状态（默认开启） */
    fun isEnabled(context: Context, name: String): Boolean {
        val prefs = context.getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_PREFIX + name, true)
    }

    fun setEnabled(context: Context, name: String, enabled: Boolean) {
        context.getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PREFIX + name, enabled)
            .apply()
        // 开关变更后旧 Schema 缓存失效（Domains 键 + 全量开关快照双重校验，见 schemasFor）
        schemaCache.clear()
    }

    /**
     * 某工具**首次出现**时把开关默认写成关（运行时才有的工具 ⇒ 目前是 MCP —— 的准入控制）。
     *
     * 为什么需要单独一个口：[isEnabled] 的兜底是 `true`，这对静态工具是对的（它们几乎都该默认可用），
     * 但第三方 MCP 工具按「默认不信任」必须默认关。同一个兜底值表达不了两种意图，
     * 于是这里在工具首次报到时落一个**显式的 false**。
     *
     * 只在该 key **不存在**时写入 ⇒ 用户此后的任何显式选择（哪怕又开回来）都不会被覆盖。
     *
     * ⚠️ 不要改成"每次连接都写 false"：那会把用户已经开好的工具在重连后强行关掉，
     * 表现为「我的设置自己变回去了」——这类"设置不生效"的抱怨极难排查。
     */
    internal fun ensureDisabledByDefault(context: Context, name: String) {
        val prefs = context.getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_PREFIX + name)) {
            prefs.edit().putBoolean(KEY_PREFIX + name, false).apply()
        }
    }

    /** 工具声明列表（仅已开启的工具），直接传给 OpenAI 兼容协议的 tools 参数（默认全量域） */
    fun schemas(context: Context): List<JSONObject> = schemasFor(context, DOMAIN_ALL)

    /**
     * 按会话场景装配工具声明：仅包含「会话启用域 ∩ 已开启开关」的工具。
     * 主 Agent 用 [SESSION_AGENT_DOMAINS]（全量），本地轻量用 [SESSION_LOCAL_DOMAINS]（空集）。
     * 后续新增会话/场景（如商店助手、答题、生图）时在此声明自己的域子集，无需改执行逻辑。
     */
    /**
     * schemasFor 结果缓存（2026-10-19 二期起并入分组维度）。
     *
     * key = (domains, 工具集版本号, 分组 id)；value = (全量工具开关快照, 分组收窄范围, Schema 列表)。
     * 每次调用读一遍开关快照（SharedPreferences 首载后为内存读，开销极小）与分组范围做双重校验，
     * 命中即跳过全部工具的 JSONObject 重建；[setEnabled] 写入后清空。
     * 调用方仅对返回的 List 做 add/remove，不修改 JSONObject 本身，共享实例安全。
     *
     * ⚠️ **key 里的版本号 [tableVersion] 不是保险而是必需品**（2026-09-20 接 MCP 时加）：
     *  - 开关快照**能**覆盖"工具名集合变化"（新工具 → snapshot 多一个 key → 不等 → 重算）；
     *  - 但它**覆盖不了**「工具名不变、schema 内容变了」：MCP server 更新了工具定义、
     *    或用户把配置指向了另一个同名不同实现的 server —— 此时 snapshot 完全相等，
     *    缓存会一直命中旧 schema，表现是「模型调用参数始终是老版本的」，且不报错。
     *  - 因此工具集一变就必须让版本号跟着变（[refreshTools]），双方一起参与缓存键。
     *
     * ⚠️ **key 里必须有分组 id、value 里必须有分组范围本身**（2026-10-19 二期）：
     *  - 少了 key 里的分组 id ⇒ 两个分组交替发请求时**串缓存**（A 组的请求命中 B 组
     *    装配好的 Schema）—— 分组隔离直接失效，且完全静默；
     *  - 少了 value 里的范围等值校验 ⇒ 用户在分组编辑里改收窄配置后，旧条目仍命中
     *    （分组 id 没变）—— 表现为"刚取消的收窄没生效"。
     *  两者分工：id 防串组，范围等值防同组内配置编辑后的陈旧。
     */
    private data class SchemaCacheKey(
        val domains: Set<String>,
        val version: Int,
        val groupId: String,
        /** 管理工具是否随装配（仅 PTC SDK 声明段为 true，见 [MANAGEMENT_ONLY_TOOLS]） */
        val includeManagement: Boolean = false,
        /**
         * 计划模式（只读期，2026-12-16 v12）：true = 只装配 [PlanMode.allows] 的工具。
         *
         * 必须进 key：同一个分组在计划模式内外装配的是**两套不同**的 Schema，
         * 不带这一位会让「刚退掉计划模式工具还没回来 / 刚进计划模式副作用工具还在」
         * —— 与分组 id 防串组是同一类缓存穿帮。
         */
        val planMode: Boolean = false,
    )

    private data class SchemaCacheValue(
        val snapshot: Map<String, Boolean>,
        val groupScope: GroupToolScope?,
        val schemas: List<JSONObject>,
    )

    private val schemaCache =
        java.util.concurrent.ConcurrentHashMap<SchemaCacheKey, SchemaCacheValue>()

    /**
     * 装配侧可见性判据（**纯函数**，单测直接锁，2026-10-19 二期抽出）。
     *
     * `schemasFor` 与 `toolMenu` 共用这一个谓词 —— 两处口径分叉过：
     * 「设置页关掉的工具不出现在菜单、却仍在下发的 Schema 里」这类事故的根因
     * 就是同一个判断写在了两处。抽出来后二者不可能不一致。
     *
     * 五个条件是**与**关系（任一不满足即不可见）：
     *  1. 域命中（会话场景只装配自己声明的域子集）；
     *  2. 全局开关为开（[setEnabled] 的 SharedPreferences，MCP 首次出现默认关）；
     *  3. 非 pageOnly（AIUI 页面直达，不进主模型 Schema）；
     *  4. **分组未收窄**（[GroupToolScope]；null = 未分组/无收窄配置，本条件恒真）；
     *  5. **计划模式只放行只读**（[PlanMode.allows]；planMode=false 时恒真，2026-12-16 v12）。
     *
     * ⚠️ 第 4/5 条都只可能**收窄**：全局关掉的工具（第 2 条已拦）任何分组都开不回来，
     * 因为分组层是 `groupScope?.excludes(name) != true` 这种纯排除判定，
     * 结构上不存在"分组把全局关的打开"的路径；计划模式同理，只做与运算。
     */
    internal fun visibleInAssembly(
        meta: ToolMeta,
        enabledSnapshot: Map<String, Boolean>,
        domains: Set<String>,
        groupScope: GroupToolScope?,
        planMode: Boolean = false,
    ): Boolean =
        meta.group in domains &&
            enabledSnapshot[meta.name] == true &&
            !meta.pageOnly &&
            groupScope?.excludes(meta.name) != true &&
            (!planMode || PlanMode.allows(meta.name))

    /**
     * @param excludeGlassesTools true = 摘掉 [GLASSES_REQUIRED_TOOLS]（乐奇聊天「本机模式」：
     *   没眼镜时不要让模型去调注定失败的工具）。过滤发生在缓存**之后**，
     *   因此不改变缓存键、也不重建 JSONObject。
     * @param groupScope 当前聊天分组的工具收窄范围（null = 未分组/无收窄，最常见路径）。
     *   来自 [com.rokidlab.phone.store.ChatStateHolder.currentGroupToolScope] ——
     *   审批侧读同一个 resolver，保证"不下发"与"调不动"同源。
     * @param planMode 计划模式（只读期，2026-12-16 v12）：true = 只装配 [PlanMode.allows]
     *   放行的只读工具（见 [visibleInAssembly] 第 5 条）。进缓存键，与分组收窄正交叠加。
     */
    fun schemasFor(
        context: Context,
        domains: Set<String>,
        excludeGlassesTools: Boolean = false,
        groupScope: GroupToolScope? = null,
        includeManagement: Boolean = false,
        planMode: Boolean = false,
    ): List<JSONObject> {
        val prefs = context.getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE)
        val tools = toolList
        val snapshot = HashMap<String, Boolean>(tools.size)
        tools.forEach { snapshot[it.name] = prefs.getBoolean(KEY_PREFIX + it.name, true) }
        // 版本号也参与 key：单靠 snapshot 捕获不了"工具名不变但 schema 变了"（见 schemaCache 注释）
        val cacheKey =
            SchemaCacheKey(domains, tableVersion, groupScope?.groupId ?: "", includeManagement, planMode)
        val cached = schemaCache[cacheKey]?.let { entry ->
            // 双重校验：开关快照相等 **且** 分组收窄范围相等（data class 按内容比）才命中
            if (entry.snapshot == snapshot && entry.groupScope == groupScope) entry.schemas else null
        }
        val result = cached ?: tools
            .filter {
                visibleInAssembly(it, snapshot, domains, groupScope, planMode) &&
                    // 第⑤层平台自管理工具：普通装配恒排除，仅 PTC SDK 声明段随装配
                    (includeManagement || it.name !in MANAGEMENT_ONLY_TOOLS)
            }
            .map { buildSchema(it) }
            .also { schemaCache[cacheKey] = SchemaCacheValue(snapshot, groupScope, it) }
        return if (excludeGlassesTools) {
            result.filterNot { functionNameOf(it) in GLASSES_REQUIRED_TOOLS }
        } else {
            result
        }
    }

    /**
     * 轻量「工具菜单」（2026-09-29，菜单探测轮专用；2026-10-23 结构化改造）。
     *
     * **按域分组 + 每条附 when_to_use 信号句**（moltq 生产实测：stub 带 when_to_use 是
     * 解决"叫不出名字就搜不到"发现缺口的关键信号；Anthropic Tool Search Tool 同款思路），
     * 不含参数定义 —— 全量工具的完整 Schema ≈ 2.8 万 input token，这份菜单 ≈ 2k。
     * 主循环在**关键词路由没命中**的任务轮把它发给模型点名
     * （`ToolIntentRouter.TOOLS_PICK_MARKER` 约定），点中后再按名装配完整 Schema。
     * 由此全部内置工具（另加 MCP 动态工具、设置页隐藏的系统性工具）**全部**进入按需装配。
     *
     * ⚠️ 数字不写死在注释里：工具总数随版本增长（README 的口径也可能漂移），
     * 权威数字以 `scripts/check_tool_wiring.py` 实跑为准（2026-10-18 审计修：
     * 本条注释曾把「103 个」从 v4.3 一直带到 v4.7，而实际已是 112+）。
     *
     * 口径与 [schemasFor] 一致：设置页禁用的不进菜单；[excludeGlassesTools] 时摘掉
     * [GLASSES_REQUIRED_TOOLS]（本机模式）；[groupScope] 的分组收窄同样生效
     * （2026-10-19 二期，与 [schemasFor] 共用 [visibleInAssembly] 谓词）。
     *
     * ⚠️ 渲染确定性（前缀缓存纪律）：[renderMenu] 按**传入顺序**分组、组内保序 ⇒
     *   同一份工具清单 ⇒ 逐字节相同的菜单文本。工具清单变化才重算，与 schema 缓存同源。
     */
    fun toolMenu(
        context: Context,
        excludeGlassesTools: Boolean = false,
        groupScope: GroupToolScope? = null,
        /** 计划模式（只读期）：菜单同样只列 [PlanMode.allows] 的工具（与 schemasFor 同口径） */
        planMode: Boolean = false,
    ): String {
        val prefs = context.getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE)
        val tools = toolList
        val snapshot = HashMap<String, Boolean>(tools.size)
        tools.forEach { snapshot[it.name] = prefs.getBoolean(KEY_PREFIX + it.name, true) }
        return renderMenu(
            tools
                // DOMAIN_ALL：菜单本来就是全域清单（不按会话域子集裁剪，那是指令路由层的职责）
                .filter { visibleInAssembly(it, snapshot, DOMAIN_ALL, groupScope, planMode) }
                // 第⑤层平台自管理工具不进菜单（模型点名面与直调面同源，见 MANAGEMENT_ONLY_TOOLS）
                .filter { it.name !in MANAGEMENT_ONLY_TOOLS }
                .filter { !(excludeGlassesTools && it.name in GLASSES_REQUIRED_TOOLS) }
                .map { meta ->
                    MenuEntry(meta.name, meta.group, whenToUseOf(meta.description(context)))
                },
        )
    }

    /** 菜单条目（[renderMenu] 的输入；纯数据，便于 JVM 单测） */
    internal data class MenuEntry(
        val name: String,
        /** 域（[ToolMeta.group]），决定分组归属 */
        val group: String,
        /** when_to_use 信号句（[whenToUseOf] 的输出；可为空 = 只列名字） */
        val whenToUse: String,
    )

    /** 域 → 菜单分组标题（模型视角的中文名）。未知域兜底用原值 —— 防新增域时静默丢组。 */
    private val MENU_GROUP_LABELS: Map<String, String> = mapOf(
        DOMAIN_INFO to "基础信息",
        DOMAIN_WEB to "联网检索",
        DOMAIN_KNOWLEDGE to "知识库",
        DOMAIN_FILES to "文件与代码",
        DOMAIN_AIUI to "AIUI 应用",
        DOMAIN_PHONE to "手机设备",
        DOMAIN_GLASSES to "眼镜设备",
        DOMAIN_MEDIA to "音乐",
        DOMAIN_TIMER to "定时与任务",
        DOMAIN_SHELL to "本机执行",
        DOMAIN_RESEARCH to "子代理",
        DOMAIN_SCREEN to "屏幕",
        DOMAIN_BROWSER to "浏览器",
        DOMAIN_DISPLAY to "展示",
        DOMAIN_GOAL to "目标",
        DOMAIN_VISION to "视觉",
        DOMAIN_HEARING to "听觉",
        DOMAIN_MCP to "外部工具（MCP）",
        DOMAIN_DSH to "插件工具（DSH）",
    )

    /**
     * 从工具描述里抽 **when_to_use 信号句**（2026-10-23，菜单结构化）。
     *
     * 取首个句读前的片段；没有句读（或句读太靠后）才截到 [maxLen]。
     * 为什么不是简单的 `take(40)`：固定长度截断会把"什么时候该用"拦腰砍断
     * （「检索本地知识库文档。检索词给…」→ 40 字截出半句话），而首句信号密度最高。
     *
     * 句读判据（中英混排）：全角 `。；！？` 与半角 `;!?` 直接算边界；半角 `.`
     * **仅当后随空格或位于串尾**才算 —— 否则 "v1.2"/"3.14"/"file.txt" 会被误切
     * （MCP 动态工具的描述大量是英文，这是实测缺口：2026-10-23 首版漏了 `.`，
     * 英文描述整段不截断，被 ToolMenuFormatTest 抓出来）。
     */
    internal fun whenToUseOf(description: String, maxLen: Int = 60): String {
        val t = description.trim()
        if (t.isEmpty()) return ""
        var cut = -1
        for (i in t.indices) {
            val c = t[i]
            val isBreak = c in "。；;!?！？" ||
                (c == '.' && (i == t.lastIndex || t[i + 1] == ' '))
            if (isBreak) {
                cut = i
                break
            }
        }
        // cut == 0（首字符就是句读，畸形描述）不视为有效边界 —— 落定长截断全取，
        // 不为畸形输入加分支（空串信号句比带前导句读的全取更糟）。
        val s = if (cut in 1 until maxLen) t.substring(0, cut) else t.take(maxLen)
        return s.trim()
    }

    /**
     * 菜单分组渲染（**纯函数**，JVM 可测；[toolMenu] 的唯一输出路径）。
     *
     * 按域分组、组内与组序均保持传入顺序（LinkedHashMap 保插入序）⇒ 同一输入
     * 逐字节同输出（缓存前缀纪律）。空 whenToUse 的条目只输出名字（不挂孤号）。
     */
    internal fun renderMenu(entries: List<MenuEntry>): String = buildString {
        val byGroup = LinkedHashMap<String, MutableList<MenuEntry>>()
        entries.forEach { e -> byGroup.getOrPut(e.group) { mutableListOf() }.add(e) }
        byGroup.forEach { (group, items) ->
            append("【").append(MENU_GROUP_LABELS[group] ?: group).append("】\n")
            items.forEach { e ->
                append("- ").append(e.name)
                if (e.whenToUse.isNotEmpty()) append("：").append(e.whenToUse)
                append("\n")
            }
        }
    }.trimEnd()

    /**
     * 只读工具声明：全域 ∩ 已开启 ∩ 风险档 = [ToolRisk.READ_ONLY]。
     *
     * 供**只读**场景装配工具（只读子代理 `ReadOnlySubagent`）。
     * ⚠️ 定时自主任务**不再**用它，改用 [schemasUnattended]（只读 ∪ 本地媒体白名单，原因见那里）。
     *
     * 为什么不复用「按域装配」：多个域里混杂副作用工具 —— `glasses` 域含 `launch_glasses_app`、
     * `phone` 域含 `call_phone`/`set_phone_alarm`、`timer` 域含 `set_timer`、
     * `media` 域含 `control_music`（旧名 `play_song`，v4.x 已改名，别在注释里复活它）、
     * `files` 域含 `save_code_file`。**按域切不干净，
     * 只能按风险档切**。无人监管时跑错一次（半夜拨号/下单/装机）代价远高于「少做一点」，
     * 因此这里宁可只给查询能力：查时间/天气/网页/知识库/设备状态/自身状态/历史对话。
     *
     * 副作用档判定完全复用 [ToolRiskMap.riskOf]（唯一登记处），新增工具只要正确登记
     * 就会自动被正确纳入/排除，无需改本函数。
     *
     * @param excludeGlassesTools true = 一并摘掉 [GLASSES_REQUIRED_TOOLS]（本机模式下的自主任务：
     *   无人值守 + 没眼镜，更需要把注定失败的工具排除干净）
     * @param groupScope 分组收窄（null = 未分组）；与 [schemasFor] 同源同语义
     */
    fun schemasReadOnly(
        context: Context,
        excludeGlassesTools: Boolean = false,
        groupScope: GroupToolScope? = null,
    ): List<JSONObject> {
        val allowed = readOnlyToolNames()
        val schemas = schemasFor(context, DOMAIN_ALL, groupScope = groupScope)
            .filter { functionNameOf(it) in allowed }
        return if (excludeGlassesTools) {
            schemas.filterNot { functionNameOf(it) in GLASSES_REQUIRED_TOOLS }
        } else {
            schemas
        }
    }

    /**
     * 只读工具名集合（纯函数，可单测）：全域工具中风险档为 [ToolRisk.READ_ONLY] 的那些。
     *
     * 这是「绝不改状态」这条安全承诺的实际落点，也是 [unattendedToolNames] 的基线。
     * 抽成不依赖 Context 的纯函数，是为了让回归测试能直接断言
     * 「拨号/装机/写文件/设定时都不在名单里」—— 新增工具若登记错了风险档，测试立刻失败。
     */
    internal fun readOnlyToolNames(): Set<String> = toolList
        .filter { runCatching { ToolRiskMap.riskOf(it.name) == ToolRisk.READ_ONLY }.getOrDefault(false) }
        .map { it.name }
        .toSet()

    /**
     * 无人值守场景**额外放行**的本地媒体工具（白名单，逐个显式登记）。
     *
     * 为什么必须有这张白名单：`control_music` 的风险档是 [ToolRisk.LOCAL_SIDE_EFFECT]
     * （调用即真的开始播放），因此被只读名单物理排除 —— 于是「16 点帮我放首《断桥残雪》」
     * 这类定时任务到点后，模型在工具列表里**看不到播歌工具**，只能生成一段文字，
     * 那段文字又被播到眼镜上，用户侧的表现就是「明明有播歌工具，却只跑到眼镜上念了一句」。
     *
     * 放行判据是「误触发代价低、且完全可撤销」：放歌只是本机出声，用户一句「停」或按暂停即可中止，
     * 与拨号/装机/改设置这类不可撤销动作不是一档。由此也划出边界：
     *  - 只登记**本机、可撤销**的媒体工具，不做「整个 `media` 域都放行」的推导
     *    （域内 `show_lyrics` 会拉起眼镜系统音乐页，属越界，仍不放行）；
     *  - 拔高工具本身的 [ToolRisk] 档来「放行」是禁止的 —— 那会一并击穿
     *    只读准入、只读子代理等所有按档判定的地方。
     */
    internal val UNATTENDED_MEDIA_ALLOWLIST: Set<String> = setOf("control_music")

    /**
     * 无人值守工具名集合（纯函数，可单测）：[readOnlyToolNames] ∪ [UNATTENDED_MEDIA_ALLOWLIST]
     * ∪（「走走拍拍」会话开启时的 look_at_view）。
     *
     * 除白名单外的副作用工具（拨号/装机/写文件/设定时/开眼镜应用）依旧不在名单里，
     * 即「自主任务绝不会自己拨号或改设置」这条承诺不变。
     *
     * look_at_view 的放行条件：用户显式开启「走走拍拍」会话（[AmbientVisionController.isSessionActive]）。
     * 该工具风险档是 LOCAL_SIDE_EFFECT（物理启动相机），常规无人值守任务里依旧不可见；
     * 仅当用户主动要求「外出时偶尔拍看周围」的会话期间才可见——显式授权即隐私边界。
     */
    internal fun unattendedToolNames(): Set<String> =
        readOnlyToolNames() + UNATTENDED_MEDIA_ALLOWLIST +
            (if (com.rokidlab.phone.proactive.AmbientVisionController.isSessionActive()) {
                setOf(com.rokidlab.phone.ai.tools.VisionToolProvider.TOOL_LOOK)
            } else {
                emptySet()
            })

    /**
     * 无人值守工具声明：全域 ∩ 已开启 ∩ [unattendedToolNames]。
     *
     * 定时触发的自主任务（`TimerAction.AgentPrompt`）的**唯一装配入口**：
     * 既要守住「无人监管时不改状态」，又要让「到点放首歌」这类低风险本地媒体需求真的能执行。
     *
     * @param excludeGlassesTools true = 一并摘掉 [GLASSES_REQUIRED_TOOLS]（本机模式下的自主任务：
     *   无人值守 + 没眼镜，更需要把注定失败的工具排除干净）
     * @param groupScope 分组收窄（null = 未分组）；与 [schemasFor] 同源同语义
     */
    fun schemasUnattended(
        context: Context,
        excludeGlassesTools: Boolean = false,
        groupScope: GroupToolScope? = null,
    ): List<JSONObject> {
        val allowed = unattendedToolNames()
        val schemas = schemasFor(context, DOMAIN_ALL, groupScope = groupScope)
            .filter { functionNameOf(it) in allowed }
        return if (excludeGlassesTools) {
            schemas.filterNot { functionNameOf(it) in GLASSES_REQUIRED_TOOLS }
        } else {
            schemas
        }
    }

    /** 工具执行中的人性化进度文案（眼镜端显示 + 手机端状态栏共用） */
    /** 过程时间线文案：查 [ToolEntry.statusText]；未声明的（伪工具等）走兜底 */
    fun statusText(name: String): String =
        entryByName[name]?.statusText
            // 伪工具的文案归各自的定义者（技能系列的"正在加载/安装技能…"写在 SkillRegistry）
            ?: if (name in com.rokidlab.phone.ai.approval.PseudoTools.names()) {
                com.rokidlab.phone.ai.SkillRegistry.statusText(name)
            } else {
                "正在执行 $name…"
            }

    /**
     * 完成态短语：由 [statusText] 派生（剥「正在」前缀与「…」尾缀），
     * 供眼镜端过程行的「√ / ×」结果行使用（「→ 正在查询电量…」→「√ 查询电量」）。
     * 派生失败兜底为工具名。
     */
    fun doneText(name: String): String =
        statusText(name).removePrefix("正在").removeSuffix("…").trim().ifBlank { name }

    /** 组装单个工具的 JSON Schema（internal：金标评测单测直接校验声明内容） */
    internal fun buildSchema(meta: ToolMeta): JSONObject =
        entryByName[meta.name]?.schema ?: com.rokidlab.phone.ai.tools.toolSchema(
            name = meta.name,
            description = "执行 ${meta.name} 工具。",
            parameters = mapOf("type" to "object", "properties" to mapOf<String, Any>()),
        )


    /**
     * 执行工具，返回给 AI 的结果文本（同步方法）。
     * @throws IllegalArgumentException 未知工具名
     */
    fun execute(context: Context, name: String, arguments: String): String {
        // B3 修复：国产/本地模型对无参工具常返回 arguments: ""，JSONObject("") 直接抛异常
        // 使整个工具轮次失败。空串按 {} 处理；非空白但非法 JSON 也兜底为空对象并告警，
        // 避免个别模型的格式瑕疵拖垮整轮对话。
        val args = if (arguments.isBlank()) {
            JSONObject()
        } else {
            try {
                JSONObject(arguments)
            } catch (e: Exception) {
                Log.w(TAG, "tool $name: invalid arguments JSON, treated as empty: ${e.message}")
                JSONObject()
            }
        }
        // 走 allProviders（静态 + 动态）：MCP 这类运行时注册的 provider 也要能命中
        val provider = allProviders.firstOrNull { name in it.toolNames }
            ?: throw IllegalArgumentException("未知工具: $name")
        val raw = provider.execute(context, name, args)
        // A1 验证层（v6.0 M1）：主循环唯一工具汇聚点上做「动作后效果核验」，
        // 三态如实回报（Verified 不追加 / Unverified、Failed 附加纠正文本，不自动重试）。
        // ⚠️ 本方法是工具结果到模型的唯一通道：新增工具调用点必须走这里，否则核验被绕过。
        return EffectVerifiers.decorate(context, name, args, raw)
    }

    /**
     * 应用名 → 包名匹配。
     * 匹配优先级：包名精确 → 商店注册名精确 → 名称包含 → 包名子串（英文/拼音）。
     * 商店名称来源：手机端内置 apps.json（BrewIndex.loadBundled）的 name ↔ packageName。
     */
    internal fun matchPackage(appName: String, installed: List<String>, context: Context): String? {
        if (installed.isEmpty()) return null
        val q = appName.trim()
        val qLower = q.lowercase()
        if (q.isEmpty()) return null

        // 1. 包名精确匹配
        installed.firstOrNull { it.lowercase() == qLower }?.let { return it }

        // 2. 商店注册名匹配（仅匹配眼镜端已安装的包）
        val nameToPkg = mutableMapOf<String, String>()
        runCatching {
            BrewIndex.loadBundled(context).forEach { app ->
                app.artifacts.mapNotNull { it.packageName }
                    .filter { it in installed }
                    .forEach { pkg -> nameToPkg[app.name] = pkg }
            }
        }
        nameToPkg[q]?.let { return it }
        nameToPkg.keys.firstOrNull { it.contains(q) || q.contains(it) }?.let { return nameToPkg[it] }

        // 3. 包名子串匹配（"小智"→xiaozhi、"B站"/"bilibili"→bili）
        val fuzzy = qLower.filter { it.isLetterOrDigit() }
        if (fuzzy.length >= 2) {
            installed.firstOrNull { pkg ->
                val lower = pkg.lowercase()
                lower.contains(fuzzy) || lower.substringAfterLast('.').contains(fuzzy)
            }?.let { return it }
        }

        return null
    }

    /** 智能体应用名匹配：名称精确 → agentId 精确 → 名称包含（双向） */
    internal fun matchAiuiAgent(context: Context, appName: String): AiuiAgentDef? {
        val q = appName.trim()
        val qLower = q.lowercase()
        if (q.isEmpty()) return null
        val agents = aiuiAgents(context)
        agents.firstOrNull { it.name == q }?.let { return it }
        agents.firstOrNull { it.agentId.lowercase() == qLower }?.let { return it }
        agents.firstOrNull { it.name.contains(q) || q.contains(it.name) }?.let { return it }
        return null
    }

    /** 通过 LabApplication 获取共享 ADB 客户端（由 CxrLHiRokidSession 懒创建并连接） */
    internal fun adbClient(context: Context): AdbShellClient? {
        val app = context.applicationContext as? LabApplication ?: return null
        return app.cxrL.getAdbShellClient()
    }

    /** 眼镜端 RokidLink 主服务（manifest `exported=true`、`foregroundServiceType=connectedDevice`） */
    private const val GLASSES_LINK_PKG = "com.rokidlab.rokidlink"
    private const val GLASSES_LINK_SERVICE = "com.rokidlab.rokidlink.KeyButtonService"

    /**
     * 确保眼镜端 RokidLink 的常驻服务在运行。
     *
     * ★ 为什么必须做：所有 CXR 自定义指令（图片下发 / 拉起页面 / 工具确认）**只有 RokidLink 订阅着才能收到**；
     * 而它没有 `BOOT_COMPLETED`，`adb install -r` 之后包状态是 `stopped=true`，不跑 = 指令全部石沉大海
     * （症状极易被误判成"功能没实现"）。实测：眼镜 `ps -A | grep rokidlink` 为空时，
     * 手机端 `show_image` / `show_lyrics` 的 CXR 路径必然失败。
     *
     * ★ 为什么只拉 Service 不拉 Activity：`KeyButtonService` 是 exported 前台服务，
     * `am start-foreground-service` **不会弹任何界面**，不打扰用户当前画面；服务已在跑时是幂等的。
     *
     * @return true = 命令已成功下发（不代表服务一定起来）
     */
    internal fun ensureGlassesLinkRunning(context: Context): Boolean {
        val client = adbClient(context) ?: run {
            Log.i(TAG, "ensureGlassesLinkRunning: no shared adb session, skip")
            return false
        }
        // start-foreground-service 在个别 ROM/版本上不存在时回退 startservice
        val cmds = listOf(
            "am start-foreground-service -n $GLASSES_LINK_PKG/$GLASSES_LINK_SERVICE",
            "am startservice -n $GLASSES_LINK_PKG/$GLASSES_LINK_SERVICE",
        )
        for (cmd in cmds) {
            val out = runCatching { client.executeShellCommand(cmd, 8_000) }
                .onFailure { Log.w(TAG, "ensure glasses link service failed: ${it.message}") }
                .getOrNull() ?: continue
            val bad = out.contains("Error", ignoreCase = true) ||
                out.contains("Exception", ignoreCase = true) ||
                out.contains("does not exist", ignoreCase = true) ||
                out.contains("Unknown command", ignoreCase = true)
            Log.i(TAG, "ensure glasses link service (bad=$bad): ${out.trim().take(140)}")
            if (!bad) return true
        }
        return false
    }

    /** 组装单个工具的 JSON Schema */
    /**
     * 解析 open_aiui_app 的启动参数。
     *
     * 只接受 JSON 对象字符串；非法输入返回 null（不下发），避免把脏串送进眼镜端页面。
     * 空串视为"不带参数"，与"传了但格式错"区分开——后者记警告便于排查模型行为。
     */
    internal fun parseLaunchParams(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        return try {
            val obj = JSONObject(s)
            obj.toString()
        } catch (e: Exception) {
            Log.w(TAG, "open_aiui_app: invalid params JSON, ignored: ${e.message}")
            null
        }
    }

}

// ===== AIUI/代码生成回合的回复收敛 =====

/** AIUI/代码生成回合允许保留的模型回复最大长度：超过视为把源码/全文当成了回复 */
private const val CODE_GEN_REPLY_MAX_CHARS = 120

/** markdown 围栏代码块（``` 与 ~~~） */
private val FENCED_CODE_BLOCK = Regex("```[^`]*```|~~~[^~]*~~~", RegexOption.DOT_MATCHES_ALL)

/**
 * 「已生成 N 个文件，保存在…项目。」这类**收尾状态句**。
 *
 * 框架（[finalizeCodeGenReply] 的权威结论）与模型（系统提示词里给的结论示例）都会产出它。
 * 它只是机器口吻的状态复述 —— 到底生成了几个文件、放在哪，过程卡片里的产物芯片 + 文件卡
 * 已经讲清楚。正文气泡已有内容时再追加一句，用户看到的就是"回复里混进了不该有的东西"
 * （2026-10-10 用户反馈）。UI 侧据此在合并正文时**不再追加**。
 */
private val CODE_GEN_STATUS_LINE = Regex("""已生成\s*\d+\s*个文件[^。]*。?""")

/**
 * 一句话是否**恰好**是 [CODE_GEN_STATUS_LINE] 那类收尾状态句（整句匹配，不做部分匹配）。
 *
 * 只认整句：正文里顺带提到"已生成 3 个文件"的句子不是状态复述，不该被当成重复而丢弃。
 */
internal fun isCodeGenStatusLine(text: String): Boolean = CODE_GEN_STATUS_LINE.matches(text.trim())

/** 形似代码的超长行前缀（用于识别模型把源码直接当成回复文本的情况） */
private val CODE_LIKE_LINE_PREFIX = Regex(
    """^(<[a-zA-Z!/]|</[a-zA-Z]|function\s|const\s|let\s|var\s|import\s|export\s|class\s|def\s|return\s|public\s|private\s|protected\s|interface\s|enum\s|struct\s|package\s|#include|\{|\}|"name"\s*:|"pages"\s*:|"window"\s*:)""",
)

/**
 * 判断文本是否含明显代码内容：含 markdown 围栏，或存在形似代码的超长行。
 */
internal fun looksLikeCodeText(text: String): Boolean {
    if (text.contains("```") || text.contains("~~~")) return true
    return text.lines().any { line ->
        val t = line.trim()
        t.length > 40 && CODE_LIKE_LINE_PREFIX.matches(t)
    }
}

/**
 * AIUI/代码生成回合的最终回复收敛（纯函数，可单测）：
 * 此类任务只允许向用户（眼镜显示 + 语音播报）输出简短结论，严禁把生成的源码原文当回复。
 * - 短小且无代码特征的自然文本：原样保留（模型正常给出的结论句）；
 * - 超长 / 含代码围栏 / 形似代码的回复：剥掉围栏后若剩余仍是短小散文则保留，
 *   否则用调用方提供的权威结论（如“已生成 4 个文件，保存在手机下载目录的 xxx 项目”）兜底。
 */
internal fun finalizeCodeGenReply(raw: String, authoritativeSummary: String?): String {
    val text = raw.trim()
    if (text.isEmpty()) return authoritativeSummary ?: "文件已生成完毕，保存在手机下载目录。"
    if (text.length <= CODE_GEN_REPLY_MAX_CHARS && !looksLikeCodeText(text)) {
        return text
    }
    // 剥掉围栏代码块，把剩余散文压成单段
    val prose = text
        .replace(FENCED_CODE_BLOCK, " ")
        .replace("```", " ")
        .replace("~~~", " ")
        .replace('`', ' ')
        .lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
    return when {
        !authoritativeSummary.isNullOrBlank() -> authoritativeSummary
        prose.length in 4..CODE_GEN_REPLY_MAX_CHARS && !looksLikeCodeText(prose) -> prose
        else -> "文件已生成完毕，保存在手机下载目录。"
    }
}
