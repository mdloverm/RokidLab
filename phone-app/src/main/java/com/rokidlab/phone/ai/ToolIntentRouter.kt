package com.rokidlab.phone.ai

/**
 * ToolIntentRouter —— 任务意图路由（2026-09-29，结构性省 token 的第二刀）。
 *
 * ## 存在的理由
 *
 * 主 Agent 每轮全量下发 ~83 个工具 Schema（≈ 1.5~2.5 万 input token）。闲聊快路
 * （[ChatFastPath]）已把「纯闲聊轮」砍到 0 个工具，但「现在这里的天气」这类**任务轮**
 * 仍然全价 —— 而它实际只需要 `get_weather` + `get_current_time` 共 2 个 Schema
 * （查天气无需 get_location：`get_weather` 省略 city 时内部自动定位，2026-09-29 起）。
 * 本路由把这类高置信意图从 83 砍到个位数。
 *
 * ## 判据：白名单关键词 → 工具名集合（不按域）
 *
 * 域是粗粒度的（`get_weather` 在 web 域、`get_location` 在 phone 域），按域装配会捎带
 * 一堆无关 Schema。所以路由结果直接给**工具名集合**，由主循环从全量装配里按名截取。
 *
 * ## 三层防线（与闲聊快路同一套哲学：宁可漏放、不可误放）
 *
 *  1. **逐规则冲突排除**（[TASK_SHAPED_CONFLICTS]）：写代码/生成页面/翻译/截图这类**任务形状**
 *     只否决与它冲突的那条意图（「写个天气 app」否决 weather），不再像早期实现那样一个词
 *     否决全部意图 —— 后者把「打开音乐」「查一下快递」这类日常轮次也误杀成全价；
 *  2. 关键词只收高置信说法，拿不准的一概不收 —— 漏放的代价只是「这轮多花两万 token」（维持原状）；
 *  3. 运行时逃生舱（主循环接线，与本文件约定配套）：路由轮的人设/上下文里注入 [escapeNote]，
 *     模型发现手头的子集不够用时只回一行 `[NEED_TOOLS]`（[ChatFastPath.NEED_TOOLS_MARKER]），
 *     主循环立即挂全量重答。子集贯穿本轮**不自动扩全量**（2026-09-29 实测：扩全量让工具循环
 *     每轮背全价 83 个 Schema，一条天气消息烧出 42.4k）；多步意图由多规则并集覆盖。
 */
internal object ToolIntentRouter {

    /** 路由输入长度上限：超长多半是粘贴的任务描述，绝不路由 */
    private const val MAX_LEN = 64

    /**
     * 菜单探测轮直接挂载的**引导工具集**（2026-09-29，用户提议）。
     *
     * 探测轮不再零工具空手探测：模型手头有联网搜索就能先查证（「怎么查快递」→ 搜出
     * 网页可查 → fetch_webpage 直接办了），有时间锚点才能解析「明天/后天」。这让
     * 「清单不够用 → [NEED_TOOLS] → 全量 83」的兜底大幅变稀 —— 大量信息类任务
     * 靠引导集 + 菜单点名就能闭环，全量只剩「模型坚持要一个清单里没有的能力」这一种触发。
     */
    val BOOTSTRAP_TOOLS: Set<String> = setOf("search_web", "fetch_webpage", "get_current_time")

    /**
     * 菜单探测轮**常驻**的核心工具集（2026-10-23，Tier 0；全网调研对齐 Anthropic
     * Tool Search Tool 的 defer_loading=false 常驻档 + moltq 分层混合曝光的 Tier 0）。
     *
     * ## 为什么菜单轮从 3 个引导工具扩到 7 个
     *
     * 旧菜单轮只挂 [BOOTSTRAP_TOOLS]（搜索/读网页/时间）—— 模型想查文件、想存代码，
     * 都必须先回一行 `[TOOLS] 名字` 再等下一轮装配，**白付一次完整模型往返**
     * （含整段历史重发，长会话里一次就是 5-15k prompt token）。业界实测（moltq 50 工具
     * 生产 trace）：Tier 0 常驻 5-8 个核心工具是分层曝光的第一层，省掉的就是这次往返。
     *
     * ## 入选判据（缺一不可）
     *
     *  1. **高频**：信息查询/时间/计算/文件勘察/代码落盘 —— 任务轮的默认动作；
     *  2. **零外部副作用或已有护栏**：查询类纯读；`save_code_file` 落「下载」目录、
     *     每次自动备份，风险档 LOCAL_SIDE_EFFECT 照常走审批；
     *  3. **不依赖眼镜**（`requiresGlasses` 的候选一概不收，本机模式下白白占 Schema）；
     *  4. **不是伪工具**（update_plan/ask_user/manage_memory/load_skill 不进 ——
     *     菜单轮保持最小伪工具面，点名/升级后再给）。
     *
     * ## 刻意不收的
     *
     * run_shell/apply_patch/edit_text_file（强能力，点名才给）、manage_timer/
     * control_music/open_phone_app（设备副作用，点名 + 审批）、delete_file（不可恢复）、
     * 眼镜域全部。漏收的代价只是多一次点名往返，误收的代价是**探测轮就能动手改用户的东西**。
     *
     * ⚠️ 集合必须与注册表名字逐字一致（改名要同步这里；`Tier0ToolsTest` 钉住 ⊆ allToolNames）。
     */
    val TIER0_CORE_TOOLS: Set<String> = setOf(
        "search_web",
        "fetch_webpage",
        "get_current_time",
        "calculate",
        "list_files",
        "read_text_file",
        "save_code_file",
        // P1-2（2026-11-30）：按需展开工具域的元工具 —— 冻结轮/探测轮常驻，
        // 清单外能力先开域再动手，把 [NEED_TOOLS] 全量兜底变成窄兜底
        "expand_domain",
    )

    /**
     * 单条意图规则：关键词/正则命中 → 只下发 [tools] 里这些工具。
     * 工具名必须与各 `*ToolProvider.tools()` 里的注册名逐字一致（改工具名要同步这里）。
     */
    private class Rule(
        val name: String,
        val keywords: Set<String> = emptySet(),
        val patterns: List<Regex> = emptyList(),
        val tools: Set<String>,
        /**
         * **独占优先级**：非空时，只有当**没有任何更高优先级规则命中**（见 [SPECIFIC_RULES]），
         * 本规则才参与并集。
         *
         * ## 为什么需要它：通用词并集膨胀（2026-10-07 实测）
         *
         * `app` 规则的关键词是「打开/启动」，`search` 是「查一下/帮我查」—— 这些是
         * **通用动作词**，任何句子都可能出现。而 music/timer/weather 规则的关键词
         * （音乐/闹钟/天气）是**领域词**，指向性明确。
         *
         * 两类同时命中时并集会白白变大：
         *  - 「打开音乐」→ music(2) ∪ app(2) = **4**（多带的 open_phone_app 纯浪费）
         *  - 「帮我打开闹钟」→ timer(3) ∪ app(2) = **5**
         *  - 「查一下明天天气」→ weather(2) ∪ search(2) = **4**
         *
         * 命中率涨了但token 被回吐 —— 这是「子集不自动扩全量」的**反面**：
         * 不是自动扩全量，而是规则之间自动并集。
         *
         * ## 判据：用**领域词优先**，不用否决词
         *
         * 「打开音乐」该走 music（「音乐」比「打开」更具体）。所以 `app`/`search`
         * 声明 [priority] = 1，凡有领域规则（priority 0）命中就自动让位。
         * **不是把「打开」从 music 里否决掉** —— 那样「查一下快递」这类纯动作句
         * 会连search 一起失效。
         */
        val priority: Int = 0,
        /**
         * 豁免全局任务形状排除（[TASK_SHAPED_CONFLICTS] 的 ALL 词表）。
         *
         * 用途：某些领域任务**天然包含** ALL 里的高置信造物词——例如「把宠物弄到眼镜」
         * 含「眼镜」「做个」等词，但这些句子是明确的任务意图而非造物。
         * 仅在命中本规则关键词时才豁免；未命中时全局排除照常生效（「写个眼镜 app」仍不路由）。
         * 默认 false，只有少数高置信领域规则（桌宠上眼镜）才开。
         */
        val ignoreGlobalShape: Boolean = false,
    )

    /** 优先级 0 = 领域规则（音乐/天气/闹钟…），命中即压过通用动作规则。 */
    private val SPECIFIC_PRIORITY = 0

    /** 优先级 1 = 通用动作规则（app 打开/启动、search 查一下），仅在无领域规则时生效。 */
    private val GENERIC_PRIORITY = 1

    /** 算式意图：消息里含「数字 运算符」形状（378*56、(128+64)×12…） */
    private val CALC_EXPR = Regex("\\d\\s*[+\\-*/×÷^]")

    /** 折扣意图：「85折」「打8折」 */
    private val DISCOUNT = Regex("\\d\\s*折")

    private val RULES = listOf(
        Rule(
            "weather",
            keywords = setOf(
                "天气", "气温", "下雨", "下雪", "降雨", "降温", "冷不冷", "热不热", "冷吗", "热吗",
                "穿什么", "带伞", "雨伞", "台风", "雾霾", "空气质量", "湿度",
            ),
            tools = setOf("get_weather", "get_current_time"),
        ),
        Rule(
            "time",
            keywords = setOf("几点", "几号", "多少号", "星期", "礼拜", "日期", "现在时间", "哪一天", "哪天"),
            tools = setOf("get_current_time"),
        ),
        Rule(
            "location",
            keywords = setOf("我在哪", "我在哪儿", "这是哪里", "这是哪儿", "我的位置", "我现在在", "定位", "附近", "周边"),
            tools = setOf("get_location", "search_web"),
        ),
        Rule(
            "calc",
            keywords = setOf("等于多少", "等于几", "计算", "算一下", "算算", "打几折", "打折", "百分之", "百分比", "次方", "开方", "开根"),
            patterns = listOf(CALC_EXPR, DISCOUNT),
            tools = setOf("calculate", "get_current_time"),
        ),
        Rule(
            "music",
            // ⚠️ 2026-10-18 审计修：去掉裸单字「歌」。它是整表最短的关键词，
            // 任何含"歌"的句子都会命中（「这首歌真好听」「别放歌了」），否定句/闲聊句
            // 误命中只是多带两个 Schema（三层保险内），但违背本文件「只收高置信说法」
            // 的纪律。改为显式说法逐条列（唱首歌/点歌/放一首…）；⚠️ 也不要退回去用
            // 「首歌」这种半截子——「这首歌真好听」照样含它（回归测试钉住）。
            // 裸「歌」（如单独一个"歌"字）不再命中——漏放的代价只是这轮落全价。
            keywords = setOf("放一首", "放首歌", "来首歌", "来首", "唱首歌", "播放", "听歌", "放音乐", "下一首", "上一首", "暂停", "音乐", "点歌"),
            tools = setOf("control_music", "get_now_playing"),
        ),
        Rule(
            "hud",
            // 2026-10-29 t10 路由缺口：HUD 三件套不在 Tier0（眼镜域刻意不收）也没有规则——
            // 「放歌时把歌词逐字弄到 HUD 上」这类混合意图命中 music 规则只带音乐工具，
            // 模型没用 [NEED_TOOLS] 逃生舱而是直接答"做不到"。HUD/贾维斯是高置信领域词
            // （不会出现在无关闲聊里），收进路由后与 music 等规则取并集即可带上 HUD 工具。
            keywords = setOf("hud", "贾维斯"),
            tools = setOf("glass_hud", "hud_display", "hud_image"),
        ),
        Rule(
            "pet_to_glasses",
            // 2026-11-26：桌宠一键上眼镜 + 指定动作。高置信说法逐条列——
            // 「把宠物弄到眼镜」「桌宠去眼镜」「让宠物跳个舞」这类任务轮若只带 hud 三件套，
            // 模型看不到高层工具会手拼 hud_video+glass_hud 或直接答"做不到"（同 hud 规则旧坑）。
            // 裸「宠物/桌宠」不收（闲聊里会提到），只收"上眼镜/做动作"的任务形状。
            keywords = setOf(
                "宠物去眼镜", "桌宠去眼镜", "宠物上眼镜", "桌宠上眼镜", "弄到眼镜",
                "送到眼镜", "显示到眼镜", "眼镜上显示宠物",
                "让宠物跳", "让桌宠跳", "让宠物做", "让桌宠做",
                "宠物跳个", "桌宠跳个", "宠物做个", "桌宠做个",
            ),
            tools = setOf("pet_to_glasses", "pet_action"),
            // 「眼镜」「做个」是 ALL 造物排除词，但这里正是高置信领域任务 ⇒ 命中本规则关键词时豁免
            ignoreGlobalShape = true,
        ),
        Rule(
            "timer",
            // 「叫我」保留但加**否定前瞻防护**（2026-10-18 审计修）：它是「7点叫我起床」
            // 这类核心说法的载体，不能像裸「歌」一样删掉；但「别叫我/不用叫我」也是合法句子，
            // 关键词路由对否定句天然无感。用固定宽度后向断言把四种否定前缀挡掉
            // （Java/Android 正则要求 lookbehind 定宽，故逐条链式写）。
            // 漏放代价仍只是落全价，误放代价是多带三个 Schema——防护是净收益。
            keywords = setOf("闹钟", "定时", "提醒", "倒计时", "计时", "叫醒"),
            patterns = listOf(Regex("(?<!别)(?<!不用)(?<!不要)(?<!甭)叫我")),
            tools = setOf("set_phone_alarm", "manage_timer", "schedule_agent_task"),
        ),
        Rule(
            "call",
            keywords = setOf("打电话", "打给", "拨打", "呼叫"),
            tools = setOf("search_contacts", "call_phone"),
        ),
        Rule(
            "calendar",
            keywords = setOf("日程", "日历", "行程"),
            tools = setOf("manage_calendar", "get_current_time"),
        ),
        Rule(
            "runs",
            // 后台/交互任务的状态问询（「跑完了吗」「还在跑吗」「刚才输出是什么」）。
            // ⚠️ 只收"查状态"的短句；带执行意图的（「帮我跑」「后台下载」）不在此列 ——
            // 那些句子里往往还有别的诉求，宁可落回全量。
            keywords = setOf("跑完了吗", "还在跑吗", "还在运行吗", "运行状态", "后台任务", "任务输出", "刚才的输出"),
            tools = setOf("list_runs", "read_run_output"),
        ),
        Rule(
            "past_chat",
            // 「我们之前聊过什么」「上次我问你的那个X」⇒ 自身历史检索（2026-12-07 随
            // 第⑤层平台自管理下沉一起落：search_past_conversations 保留模型面并补路由）。
            // 关键词全部要求「问/聊/会话/对话」的组合形状；裸「之前/上次」太宽不收
            // （「之前的文件改一下」是文件任务，会误路由）。
            keywords = setOf(
                "我问过", "上次我问", "之前我问", "我们聊过", "聊过什么", "上次聊",
                "历史会话", "历史对话", "搜会话", "搜对话", "之前的对话", "过去的对话",
            ),
            tools = setOf("search_past_conversations"),
        ),
        // ── 以下三条2026-10-07 按覆盖率探针（ToolRouteCoverageProbe）补 ──
        // 之前这些高频轮次全价背105 个 Schema，原因是压根没规则，不是被误杀。
        Rule(
            "search",
            // 「查快递/查订单/搜一下 X」这类**信息查询** ⇒联网检索即可解决。
            // ⚠️ 只收「查询/搜索」语义；「订外卖」「叫车」是**下单动作**，本工具办不了，
            // 交location 也不对 —— 让它们落全量（无对应工具，属能力缺口）。
            keywords = setOf("查快递", "快递到哪", "物流", "查订单", "查物流", "搜索结果", "帮我查", "查一下"),
            tools = setOf("search_web", "fetch_webpage"),
            // 通用动作词：「查一下明天天气」已有 weather 领域规则，不该再捎带 search
            priority = GENERIC_PRIORITY,
        ),
        Rule(
            "app",
            // 「打开空调」这类**开/关手机应用**。open_phone_app 同时能列应用与启动，
            // 带上 list_phone_app 让模型先确认应用名存在，不必在全量里摸索。
            // ⚠️ 高危动作（发短信/卸载/安装）**刻意不收** —— 它们在 ApprovalGate 里
            // 必然 Deny，路由给它们等于让用户以为能直接办。
            keywords = setOf("打开", "启动", "开一下", "帮我打开", "帮我启动"),
            tools = setOf("open_phone_app", "list_phone_apps"),
            // 通用动作词：「打开音乐」让位 music、「帮我打开闹钟」让位 timer
            priority = GENERIC_PRIORITY,
        ),
        Rule(
            "nearby",
            // 「附近有什么好吃的」这类**本地生活检索** ⇒ 搜索为主、GPS 只做定位参考。
            // ⚠️ 「搜索/搜一下/查一下」对**这条**规则是否决（见 TASK_SHAPED_CONFLICTS）——
            // 用户说「搜一下附近的超市」时真正要的是搜索工具，不该顺手把 GPS 带进来；
            // 只说「附近有什么」不带搜索词才给 get_location。
            keywords = setOf("附近有什么", "周边有什么", "附近有什么好吃的", "附近推荐", "周边推荐", "附近有哪些"),
            tools = setOf("search_web", "get_location"),
        ),
        // ── 2026-12-18：DSH 插件 / MCP / 主题 / 壁纸 / ADB 管理类补路由 ──
        // 这些管理动作过去没有规则：用户说「安装 dsh-pet」「卸载 wallpaper-mcp」时
        // 只能落全量或探测轮再点名，工具域装配慢半拍。只收高置信管理说法。
        Rule(
            "dsh",
            keywords = setOf("dsh", "插件", "插件市场", "插件中心"),
            tools = setOf(
                "search_dsh_plugins", "install_dsh_plugin",
                "uninstall_dsh_plugin", "list_installed_dsh_plugins",
            ),
        ),
        Rule(
            "mcp",
            keywords = setOf("mcp", "mcp服务器", "mcp server", "外部工具"),
            tools = setOf(
                "uninstall_mcp_server", "list_installed_dsh_plugins",
                "search_dsh_plugins", "install_dsh_plugin",
            ),
        ),
        Rule(
            "theme",
            keywords = setOf("主题", "配色", "换肤"),
            tools = setOf("manage_dsh_theme", "delete_dsh_theme", "make_theme"),
        ),
        Rule(
            "wallpaper",
            keywords = setOf("壁纸", "聊天背景", "背景图", "换背景"),
            tools = setOf("manage_dsh_wallpaper", "delete_dsh_wallpaper", "make_theme"),
        ),
        Rule(
            "adb",
            // 「在眼镜上执行 adb 命令」「把文件推到眼镜」天然含全局排除词「眼镜」「文件」，
            // 但它们是高置信的 ADB 管理任务 ⇒ 命中本规则关键词时豁免全局任务形状。
            keywords = setOf(
                "adb", "adb shell", "shell 命令", "执行命令",
                "推到眼镜", "推送到眼镜", "眼镜上执行", "眼镜上运行", "眼镜执行",
            ),
            tools = setOf("adb_shell", "adb_push", "list_glasses_files", "download_glasses_file"),
            ignoreGlobalShape = true,
        ),
        Rule(
            "photo",
            // 「拍照/拍张照」：「拍照」在 ALL 造物排除词里（防止「拍照搜题 app」这类任务被误路由），
            // 但单说拍照是明确的高置信拍摄意图 ⇒ 命中本规则关键词时豁免全局任务形状。
            // 本机模式取景走手机系统相机 take_phone_photo（look_at_view 因 requiresGlasses
            // 会被本机模式整条摘除）；眼镜模式两者都在清单里由模型按场景选。
            keywords = setOf("拍照", "拍张照", "拍一下照", "拍个照", "照一张", "用手机拍", "手机拍一张"),
            tools = setOf("take_phone_photo", "look_at_view", "get_current_time"),
            ignoreGlobalShape = true,
        ),
    )

    /**
     * 任务形状词 → **被它否决的规则名**集合。
     *
     * ## 为什么是「逐规则」而不是早期的一刀切
     *
     * 早期实现是一份全局 `STRUCTURAL_HINTS` 列表，句子里出现任意一个词就整体不路由。
     * 意图本意是拦「看着像意图、实际是任务」的句子（写个天气 app ≠ 查天气），但它把
     * 「打开音乐」「查一下快递」「应用商店」这类**日常高频轮次**一起误杀了 —— 那批词
     * 恰恰不是任务形状，只是恰好带了「动作感」。结果是路由只覆盖 14/105 个工具，
     * 而这些轮次白白全价背105 个 Schema。
     *
     * ## 三类归属
     *
     *  - `ALL`：真任务形状，对任何意图都否决（写/代码/页面/翻译/截图…）。保留原语义。
     *  - 具体规则名：只否决那一条。「帮我搜一下附近的超市」里 `搜索` 对 location 是
     *    「别顺手把读GPS 的 get_location 也带进来」的意思（搜超市不需要定位），
     *    而对 weather 完全无害 —— 逐规则之后，一句话里的多个意图能各走各的。
     *  - 不出现：不否决。「打开」之于 music 是**正向信号**（「打开音乐」= 放歌），
     *    早期把它当结构排除词，等于把音乐轮次全价背105 个 Schema。
     *
     * ⚠️ 锁 `ToolIntentRouterTest.task-shaped sentences are never routed` 与
     * `true task shapes still block every rule` —— 加词前先想清楚它在哪条规则上是反向信号。
     */
    private const val ALL = "*"

    private val TASK_SHAPED_CONFLICTS: Map<String, Set<String>> = mapOf(
        // 真任务形状：写/做/生成一个东西出来，与任何意图都不冲突地属于「任务」
        ALL to setOf(
            "写", "做一", "做个", "生成", "页面", "代码", "网页", "网站", "http", "www.", ".com", ".cn",
            "aiui", "翻译", "知识库", "文件", "视频", "图片", "画", "截图", "截屏", "拍照", "眼镜",
            // ⚠️ 2026-12-18 撤下「安装/卸载」：它们是 DSH 插件/MCP/AIUI/APK 的**管理动作**，
            // 不是造物任务——用户说「安装 dsh-pet」「卸载 wallpaper-mcp」时 Router 会
            // 正确装配 DSH/MCP 域让模型直接调工具，退回任务形状会把工具域挡掉导致
            // 模型看不到对应工具只能瞎答。
            // "安装", "卸载",
        ),
        // 「写个天气 app」「做一个天气页面」—— 对天气是造物，不是查询
        //（只挂 weather：time 无此歧义，「天气app几点更新」该照常路由）
        "weather" to setOf("应用", "app"),
        // 搜索是独立任务，不抢 location 路由（否则「搜下附近的超市」会把 GPS 工具带进来）
        "location" to setOf("搜索", "搜一下", "查一下", "查查"),
        // 同理对 nearby：用户明说「搜一下」就只给搜索工具，别顺手把 get_location 塞进来
        "nearby" to setOf("搜索", "搜一下", "查一下", "查查"),
        // ⚠️ 「打开」对 app 规则是**正向信号**，但对音乐是替代说法（「打开音乐」）。
        // 不否决 music ⇒ 打开音乐仍只带2 个工具（2026-10-07 探针 B 组必须保持 100%）。
    )

    /**
     * 是否路由 + 路由到哪些工具。返回 null = 不路由（主循环照旧装配全量）。
     * 多意图取并集（「查下天气然后明早七点提醒我」→ 天气∪提醒）。
     */
    fun route(text: String): Set<String>? {
        val t = text.trim()
        if (t.isEmpty() || t.length > MAX_LEN) return null
        // 多行：粘贴的任务描述，不路由
        if (t.contains('\n') || t.contains('\r')) return null
        val lower = t.lowercase()
        val matched = RULES.filter { rule ->
            val hit = rule.keywords.any { lower.contains(it) } ||
                rule.patterns.any { it.containsMatchIn(t) }
            hit && !hasRuleLevelConflict(lower, rule.name)
        }
        if (matched.isEmpty()) return null
        // 全局任务形状：一眼就是「要造个东西出来」，任何意图都不路由。
        // 但高置信领域规则（桌宠上眼镜）声明 ignoreGlobalShape——它天然含「眼镜/做个」等造物词，
        // 且已命中自己的关键词，属明确任务意图；此时豁免，避免再次踩「模型答做不到」的坑。
        if (hasGlobalTaskShape(lower) && matched.none { it.ignoreGlobalShape }) return null
        // 通用动作规则让位给领域规则（「打开音乐」走 music，不捎带 open_phone_app）
        val specific = matched.filter { it.priority == SPECIFIC_PRIORITY }
        val effective = if (specific.isNotEmpty()) specific else matched
        return effective.flatMap { it.tools }.toSet()
    }

    /** 命中全局任务形状词表（写/代码/页面/翻译/截图…）。 */
    private fun hasGlobalTaskShape(lower: String): Boolean =
        TASK_SHAPED_CONFLICTS[ALL]!!.any { lower.contains(it) }

    /**
     * 该规则是否被**自己那一份**任务形状词表否决。
     *
     * 注意是**否决单条规则**而非整体落回全量 —— 这正是与早期一刀切的区别：
     * 「帮我搜一下附近的超市」里的「搜一下」只否决 location（避免顺手把读 GPS 的
     * `get_location` 带进来），而同一句若还有 weather 意图，weather 规则不受影响。
     */
    private fun hasRuleLevelConflict(lower: String, ruleName: String): Boolean =
        TASK_SHAPED_CONFLICTS[ruleName]?.any { lower.contains(it) } == true

    /**
     * 菜单探测轮的点名标记：模型从工具菜单里选中工具时按约定只回复这一行 +
     * 工具名清单（分隔符随意，解析按「注册表已知名字是否出现在回复里」宽匹配）。
     */
    const val TOOLS_PICK_MARKER = "[TOOLS]"

    /**
     * 解析菜单探测轮的点名回复。
     *
     * 返回值三态：
     *  - `null` = 回复里没有 [TOOLS_PICK_MARKER]（模型直接作答了 —— 调用方按最终回复收尾；
     *    注意它对 `[NEED_TOOLS]` 也返回 null，那个标记由 [ChatFastPath.needsUpgrade] 判定）；
     *  - 空集 = 有标记但一个已知工具名都没对上（调用方应全量兜底，不能让模型空手）；
     *  - 非空 = 点中的已知工具名。只认注册表里的名字 —— 模型拼错、编造的名字自动丢弃。
     *
     * 匹配是「名字是否出现在回复里」的宽松策略：不依赖分隔符/格式，模型用顿号、
     * 逗号、换行列名单甚至带句前缀都解析得出来。
     */
    fun parseToolPick(content: String?, known: Set<String>): Set<String>? {
        val c = content?.trim().orEmpty()
        if (c.isEmpty() || c.length > 2000) return null
        if (!c.contains(TOOLS_PICK_MARKER, ignoreCase = true)) return null
        // 归一化匹配（2026-10-21 刷屏事故修）：模型点名会把 snake_case 写成连写
        // （真机案例：回复 "glasshud,huddisplay[TOOLS]" ×N —— 想点 glass_hud/hud_display）。
        // 严格 contains 对不上 ⇒ 空集；若调用方 wantsFull 判据没接住（实词开头不 markerLike）
        // 就把标记复读原样播给用户。双方都折叠掉 _/- 再比对，拼错分隔符也能点中。
        val folded = c.lowercase().replace("_", "").replace("-", "")
        return known.filter { name ->
            val k = name.lowercase().replace("_", "").replace("-", "")
            folded.contains(k)
        }.toSet()
    }

    /**
     * 路由轮注入上下文尾部的逃生舱说明：告知模型本轮只有子集、不够用时按约定喊 [NEED_TOOLS]。
     * 与 [ChatFastPath.needsUpgrade] 共用同一个标记 —— 升级判定只有一份。
     */
    fun escapeNote(names: Set<String>): String =
        // 2026-11-30 P1-1 措辞对齐：装配面从"与请求直接相关的路由子集"变为"会话冻结面
        // （Tier0 ∪ 会话累计）"，"与这条请求直接相关"的说法不再成立。
        "【工具子集提示】本轮只下发了会话常驻工具面（${names.sorted().joinToString("、")}）。" +
            "如果你判断必须使用其他工具才能正确完成请求，请只回复一行 " + ChatFastPath.NEED_TOOLS_MARKER +
            "（不要输出任何其他内容），系统会挂载全量工具让你重新作答。"

    /**
     * 路由子集轮的回复是否是「约定标记开头」—— 子集轮里模型正常作答不会以 `[` 开头，
     * 以它开头基本只可能是约定标记（含模型把 [NEED_TOOLS]/[TOOLS] 写变形的情况）。
     * 调用方据此升级全量，防止把标记当正文播给用户。
     */
    fun isMarkerLike(content: String?): Boolean =
        content?.trim().orEmpty().startsWith("[")

    /**
     * 「续说词」判定（2026-10-09，P1-10）：这条消息是不是**在接着上一轮继续做同一件事**。
     *
     * ## 为什么需要（gps-live 事故）
     *
     * 关键词路由对续说词**天然无命中**（「继续」「重写」「显示拿不到位置」里没有任何领域词），
     * 于是它们全部落到**菜单探测轮** —— 而探测轮原来只挂 3 个引导工具（搜索/读网页/时间）、
     * **没有写文件的能力**，模型必须先回一行 `[TOOLS] 名字` 才拿到真正要用的工具。
     *
     * 后果在真机上很具体（T5/T6/T7 三轮）：
     *  - 用户说「重写」「继续」，agent 每轮**先白花一次探测往返**；
     *  - 探测轮里**没有 `save_code_file`** ⇒ 它想改也改不了，只能再读一遍文件；
     *  - 「重写」还因为含「写」被 `TASK_SHAPED_CONFLICTS[ALL]` **全局否决**路由
     *    （那条规则本意是拦"写个天气 app ≠ 查天气"，对"改已有项目"是判据错位）。
     *
     * ⇒ 判据：**续说词 + 会话已进入动手场景**时，不该再走探测（直接把工具给全）。
     *
     * ⚠️ 2026-10-23 Tier0 常驻后本条机制**依然保留**，但定位变了：探测轮现在挂着
     * [TIER0_CORE_TOOLS]（含 save_code_file）+ 会话累计点名集，"探测轮改不了文件"
     * 这个最痛的后果已消解；continuationTurn 的价值收窄为"观测域桶比常驻面更全"。
     * 别因为 Tier0 能兜底就删这条 —— 域桶给的是**上一轮真用过的那几个域**，
     * 比 Tier0 的通用面更贴任务，且不依赖模型肯不肯点名。
     *
     * ## 为什么判据是"白名单 + 调用方补会话态"两段
     *
     * 单看句子无法知道"继续"是继续什么 —— 可能是继续聊，也可能是继续改代码。
     * 所以本函数只回答"**这句话是不是在指代上一轮的产物**"，
     * "上一轮是不是真的在动手"由调用方用会话态（`lastTurnHadToolCalls`）补齐。
     * 两段分开的好处：本函数是纯函数可单测，会话态判断留在能拿到状态的调用点。
     */
    fun isContinuation(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty() || t.length > MAX_LEN) return false
        if (t.contains('\n') || t.contains('\r')) return false
        val lower = t.lowercase()
        return CONTINUATION_WORDS.any { lower.contains(it) }
    }

    /**
     * 续说词表。刻意收窄成"**指向上一轮产物**"的说法：
     *  - 只收「继续/接着/往下」这类**明确的衔接词**；
     *  - 以及「重写/重新做/改一下/修一下/还是不行」这类**对既有产物的再加工**；
     *  - ⚠️ **不收**「再来一首」「下一个」这类**开启新对象**的词 —— 那不是续做，
     *    而"再来一首歌"恰恰要的是 music 规则，被这里抢走反而更糟。
     */
    private val CONTINUATION_WORDS = setOf(
        "继续", "接着", "往下", "接上", "续上",
        "重写", "重新写", "重新做", "重做", "再改", "改一下", "改下", "修一下", "修下",
        "还是不行", "还是没", "没效果", "不行啊", "还不行", "依然", "仍然不",
        "还有问题", "哪里有问题", "哪里不对",
    )
}
