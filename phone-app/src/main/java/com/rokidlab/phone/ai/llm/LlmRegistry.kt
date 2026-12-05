package com.rokidlab.phone.ai.llm

import android.content.Context
import android.util.Log
import com.rokidlab.phone.ai.ChatTurn
import com.rokidlab.phone.ai.LocalOllamaManager
import com.rokidlab.phone.ai.OpenAiService
import com.rokidlab.phone.ai.dsh.PluginServiceKeys
import com.rokidlab.phone.ai.dsh.PluginServiceRegistry
import com.rokidlab.phone.ai.workbuddy.WorkBuddyAuth
import com.rokidlab.phone.ai.trae.TraeAuth
import com.rokidlab.phone.ai.trae.TraeProtocolAdapter
import com.rokidlab.phone.domain.AiConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * LLM 接缝的**唯一入口**（`llm` 接缝的 Service Definition）。
 *
 * 改造前的问题（2026-09-19）：`OpenAiService` 在三个地方被各自 new 出来，每个地方都自己决定
 * 超时、要不要附加本地调参、要不要开思考：
 *  - `AiConversationService`：`readTimeout = if (local) 180s else 30s`，本地才附 `extraBody`
 *  - `TimerScheduler`：写死 `8s`
 *  - `ChatSettingsDialog`：什么都不传（拿默认 30s）
 * 同时"这是不是本地端点"的判断（`contains("127.0.0.1") || contains("localhost") || contains("11434")`）
 * 在别处还有另外几份各写各的。于是"换/加一个模型"要在多处同步改，
 * 而"模型支持什么"这件事干脆没有任何地方表达（见 [ModelCapabilities] 的说明）。
 *
 * 现在：**构造客户端只走 [newService]**、「是不是本地」只走 [isLocalBase]、
 * 「模型支持什么」只走 [capabilities]。所有消费方（对话主循环 / 后台任务 / 设置页）
 * 读的是同一份答案。
 *
 * @see ModelCapabilities 能力数据面
 * @see ModelPresets 内置模型家族表（Provider 侧）
 * @see ModelCapabilityProbe 把"猜"变成"实测"的探测
 * @see CapabilityCache 探测结论落盘
 */
internal object LlmRegistry {
    private const val TAG = "LlmRegistry"

    /** reasoning_effort 默认档：主对话任务轮（P0-5，2026-10-01） */
    private const val REASONING_EFFORT_TASK = "medium"

    /** reasoning_effort 调研档：只读子代理（P0-5，2026-10-01） */
    private const val REASONING_EFFORT_SUBAGENT = "high"

    // ═══════════════════ 请求档位（Profile）═══════════════════

    /**
     * 主对话链路的远程读超时。
     *
     * 保持 30s 是刻意的：远程端点读超时也等于「用户打断」的让出时间上界 ——
     * SSE 阻塞在 readLine 期间无法感知 `isCancelled`，超时太长会让打断变成"点了没反应"。
     * 代码生成轮需要更长时间时由调用方在请求级传大值（见 `chatTurnStream` 的 readTimeout）。
     */
    private const val CHAT_REMOTE_TIMEOUT_MS = 30_000

    /**
     * 主对话链路**思考轮**的远程读超时。
     *
     * 思考开启（[Options.thinkingEnabled]=true）时 reasoning 先于正文产出；探测/收尾的
     * 非流式调用在响应开始前没有任何字节流动，30s 读超时会在思考中途就判死整轮。
     * 流式调用虽然每帧都续命，但思考首帧之前的等待同样吃这个超时。120s 对
     * medium 强度的思考足够，又远小于本地超时，打断让出时间仍有界。
     */
    private const val CHAT_REMOTE_THINKING_TIMEOUT_MS = 120_000

    /**
     * 主对话链路的本地读超时。
     *
     * 放宽到 3 分钟：本地 Ollama 首次加载模型（几 GB 权重进内存）或思考模型首字，
     * 远超 30s，用远程超时会在首包到达前就超时、白白重放整轮。
     */
    private const val CHAT_LOCAL_TIMEOUT_MS = 180_000

    /**
     * 后台轻量链路（定时任务的自然语言解析等）。
     *
     * 写死 8s 沿用改造前的取值：这类任务**失败是可以接受的**（顶多把原始文本原样展示），
     * 而等待是有代价的（用户正等着定时任务触发的结果）。不该跟主对话共用超时。
     */
    private const val BACKGROUND_TIMEOUT_MS = 8_000

    /** 压缩摘要精炼档（[Profile.DIGEST]）的远程读超时 */
    private const val DIGEST_TIMEOUT_MS = 15_000

    /** 请求档位：决定超时与是否附加本地调参，让调用方不必再自己拼这些 */
    enum class Profile {
        /** 主对话（乐奇聊天 / 眼镜语音 / 拍照答题） */
        CHAT,

        /** 后台一次性调用（定时任务解析等），超时短、失败可弃 */
        BACKGROUND,

        /**
         * 只读子代理（`research_subtask` 的多轮调研循环）。
         *
         * 为什么不能复用 [BACKGROUND]：那个档位是"**失败可以接受**"的短调用（8s，超时就把原文
         * 原样展示）；子代理要连跑好几轮工具 + 读网页，8s 必然不够，而且它是**同步调用**
         * （主循环在等它的结论），超时等于把一次正常调研判死。
         * 也不能复用 [CHAT]：子代理不接用户的"思考开关"（那是交互语境的偏好），
         * 也不该继承本地 OLLAMA 的聊天调参。
         */
        SUBAGENT,

        /**
         * 压缩摘要精炼（`AgentSessionStore` 的 digestRefiner）：把被压缩的早期对话轮
         * 重写成一份信息密度更高的滚动摘要。
         *
         * 为什么不能复用 [SUBAGENT]：那个档位固定**开思考**（调研要交叉比对），而摘要
         * 是"压缩原文要点"的机械活，思考只会白白烧预算与时间 —— 且它跑在回复已送达之后，
         * 用户对它的延迟最不宽容。
         * 为什么不能复用 [BACKGROUND]：8s 对 6000+ 字符的输入偏紧（超时退回本地摘要虽无害，
         * 但失败率高了功能就形同虚设）；给 15s，覆盖远程端点正常生成一版摘要的耗时。
         * **失败可弃**（本地摘要兜底）与 [BACKGROUND] 同性质，这点写在调用方的文档里。
         */
        DIGEST,
    }

    /**
     * 本次调用附带的运行时参数。
     *
     * @param thinkingEnabled 是否开启长思考（仅在线 DeepSeek 系生效；本地由 [localParams] 自己调）
     * @param localParams 本地 Ollama 的自定义请求参数（`{"think":false,"options":{"num_ctx":2048}}`）；
     *   远程端点**不附加** —— 这些字段是 Ollama 专有，发给 OpenAI 兼容端点会 400
     */
    data class Options(
        val thinkingEnabled: Boolean = false,
        val localParams: JSONObject? = null,
        /** 思考深度分档（P0-5）：仅 thinkingEnabled 时生效；null = 用该 profile 的默认档 */
        val reasoningEffort: String? = null,
    )

    // ═══════════════════ 路由解析 ═══════════════════

    /**
     * 是否本机回环端点（= 本地 Ollama）。
     *
     * 判断口径收口在此处：改造前同样的三条件判断在 `AiConversationService` 与
     * `LocalOllamaManager` 各写了一遍，任何一处漏改都会让本地模型的超时/参数附加失效。
     */
    fun isLocalBase(baseUrl: String): Boolean {
        val b = baseUrl.lowercase()
        return b.contains("127.0.0.1") || b.contains("localhost") || b.contains("11434")
    }

    /**
     * 是否 WorkBuddy 原生 provider 端点（2026-11-29）。
     *
     * 判据：host 命中 copilot.tencent.com / workbuddy.cn / workbuddy.ai。命中后
     * newServiceBuiltIn 会注入 WorkBuddy 身份头（X-IDE-* / X-Product / X-User-Id …
     * 否则上游 11128 拒）+ 用缓存的 OAuth access token 覆盖 apiKey。
     * 未登录时身份头为空、apiKey 保持槽位原值 → 请求照发，由上游返回 401 提示重新登录。
     */
    fun isWorkBuddyBase(baseUrl: String): Boolean {
        val b = baseUrl.lowercase()
        return b.contains("copilot.tencent.com") ||
            b.contains("workbuddy.cn") || b.contains("workbuddy.ai")
    }

    /** WorkBuddy 端点专属的额外头 + apiKey（未登录时头为空、key 原样返回） */
    private fun workBuddyExtras(cfg: AiConfig): Pair<String, Map<String, String>> {
        if (!isWorkBuddyBase(cfg.baseUrl)) return cfg.apiKey to emptyMap()
        val token = WorkBuddyAuth.cachedAccessToken()
        val headers = WorkBuddyAuth.cachedChatHeaders()
        // 有 OAuth token 就覆盖槽位 apiKey（槽位里存的也是 token，但缓存的是刷新后的最新值）
        return (token?.takeIf { it.isNotBlank() } ?: cfg.apiKey) to headers
    }

    /**
     * 是否 Trae（国内版 SOLO）原生 provider 端点（2026-11-29）。
     *
     * 判据：host 命中 `trae-api-cn.mchost.guru`（Trae 的 API 网关域名）。
     * 命中后：
     *  - 注入 `Cloud-IDE-JWT` 等身份头（见 [TraeAuth.chatHeaders]）；
     *  - 注入 [TraeProtocolAdapter]（请求体改写 + SSE 翻译，上游不是 OpenAI 协议）；
     *  - 思考控制：⚠️ 旧注释「上游不认 thinking / reasoning_effort 会 4001」**已被
     *    2026-11-30 真机原始帧证伪**——改写后请求体带着 thinking 字段透传，未被拒但
     *    **被忽略**（glm-5.3-flash reasoning 照常输出）。reasoning_effort 未实测，
     *    由 [ReasoningEffortMatrix] 按 DSH 矩阵尝试下发、被拒由退避机制兜底。
     */
    fun isTraeBase(baseUrl: String): Boolean =
        baseUrl.lowercase().contains("trae-api-cn.mchost.guru")

    /** Trae 端点专属头 + apiKey（未登录时头为空、key 原样返回） */
    private fun traeExtras(cfg: AiConfig): Pair<String, Map<String, String>> {
        if (!isTraeBase(cfg.baseUrl)) return cfg.apiKey to emptyMap()
        val token = TraeAuth.cachedAccessToken()
        return (token?.takeIf { it.isNotBlank() } ?: cfg.apiKey) to TraeAuth.cachedChatHeaders()
    }

    /** 解析本次请求真正会打到哪个模型、它有哪些能力 */
    fun route(cfg: AiConfig, ctx: Context? = null, options: Options = Options()): ModelRoute {
        val local = isLocalBase(cfg.baseUrl)
        return ModelRoute(
            id = ModelRoute.keyOf(cfg.baseUrl, cfg.model),
            provider = ModelPresets.providerOf(cfg.baseUrl, cfg.model),
            model = cfg.model,
            baseUrl = cfg.baseUrl,
            isLocal = local,
            capabilities = capabilities(cfg, ctx, options),
        )
    }

    /**
     * 模型能力的解析入口（**不发网络请求**，可在主线程调用）。
     *
     * 证据链按可信度从强到弱，先命中先返回：
     *  1. **本机实测**（[CapabilityCache]，标 [CapabilitySource.PROBED]）—— 只覆盖图像能力，
     *     其余字段仍取下面两级的结论（探测只验证了图像这一件事，不该顺手改写别的）；
     *  2. **服务端自报**（仅本地 Ollama 有，[CapabilitySource.DECLARED]）；
     *  3. **内置模型表**（[ModelPresets]，[CapabilitySource.PRESET]）；
     *  4. **保守默认**（[ModelPresets.ASSUMED]：图像能力未知 ⇒ 允许尝试、失败回退）。
     *
     * 本地模型还会被 [Options.localParams] 里的 `options.num_ctx` 覆盖上下文窗口 ——
     * 用户在本地页手填的参数就是这次请求真正用的窗口，比任何来源都准。
     */
    fun capabilities(
        cfg: AiConfig,
        ctx: Context? = null,
        options: Options = Options(),
    ): ModelCapabilities {
        val local = isLocalBase(cfg.baseUrl)
        val base = declaredCapabilities(cfg.model, local)
            ?: ModelPresets.lookup(cfg.model, local)
            ?: ModelPresets.ASSUMED
        var caps = CapabilityCache.read(ctx, cfg.baseUrl, cfg.model)
            ?.let { base.withImage(it.image, CapabilitySource.PROBED) }
            ?: base
        if (local) {
            val numCtx = options.localParams?.optJSONObject("options")?.optInt("num_ctx", 0) ?: 0
            if (numCtx > 0) caps = caps.withContextWindow(numCtx)
        }
        return caps
    }

    /** 把本地 Ollama 自报的能力翻译成 [ModelCapabilities]；没有自报信息返回 null */
    private fun declaredCapabilities(model: String, local: Boolean): ModelCapabilities? {
        if (!local) return null
        val d = LocalOllamaManager.cachedCapabilitiesOf(model) ?: return null
        // 旧版 Ollama 两者都不给 → 视作"没有自报"，交给内置表，别把一个空表当成"什么能力都没有"
        if (d.capabilities.isEmpty() && d.contextLength <= 0) return null
        return ModelCapabilities(
            contextWindow = d.contextLength,
            // 自报表非空时它是权威答案；为空则沿用保守默认（支持工具）
            supportsTools = if (d.capabilities.isEmpty()) true else d.supportsTools,
            supportsImage = if (d.capabilities.isEmpty()) null else d.supportsVision,
            supportsStreaming = true,
            // Ollama 的 "thinking" 指的是"这是个思考型模型"，与 DeepSeek 专有的
            // `thinking:{"type":"disabled"}` 关思考字段不是一回事，本地一律不下发该字段
            supportsThinkingDisable = false,
            source = CapabilitySource.DECLARED,
        )
    }

    // ═══════════════════ 客户端构造（唯一入口）═══════════════════

    /**
     * 按档位构造 OpenAI 兼容客户端。**所有 `OpenAiService` 的 new 都应走这里。**
     *
     * 调用方零改动地保留原有行为：本地才附 `localParams`、本地不下发关思考字段、
     * 各档位超时与改造前逐项一致。
     */
    fun newService(cfg: AiConfig, profile: Profile, options: Options = Options()): OpenAiService {
        // 插件接缝（dsh 兼容设计 §四）：无覆盖时 inject 直接返回 builtIn，逐字等于原行为。
        // 上下文只传 profile.name——刻意不让 dsh 包反向依赖 domain.AiConfig / llm.Profile。
        // 产出类型是强类型 OpenAiService（见 PluginServiceKeys.LLM_FACTORY）：插件返回错类型
        // 或抛异常时，inject 内部静默回落本函数，不会把异常冒泡进主循环。
        return PluginServiceRegistry.inject(
            key = PluginServiceKeys.LLM_FACTORY,
            context = profile.name,
            builtIn = { _: String -> newServiceBuiltIn(cfg, profile, options) },
        )
    }

    /** 内置构造实现（原 newService 方法体逐字保留）；仅在无覆盖或插件失败时执行。 */
    private fun newServiceBuiltIn(cfg: AiConfig, profile: Profile, options: Options = Options()): OpenAiService {
        val local = isLocalBase(cfg.baseUrl)
        // ⚠️ Trae 与 WorkBuddy 互斥（host 判据不重叠），后者优先判断以保持既有顺序
        val trae = !isWorkBuddyBase(cfg.baseUrl) && isTraeBase(cfg.baseUrl)
        // conversation_id 前缀缓存指纹：只对已知支持该字段的 WorkBuddy 网关打开。
        // Trae 走私有协议改写会把该字段丢掉，标准端点/本地 Ollama 则可能整请求 400。
        val convIdOptIn = !trae && isWorkBuddyBase(cfg.baseUrl)
        // 输出预算按已知窗口收敛（避免小窗口端点 400 白烧一整轮固定开销）。
        // ⚠️ 本地 Ollama 不收敛：它对超窗口 max_tokens 通常容忍，且用户可自调 num_ctx；
        //    贸然砍到窗口一半会让"写大文件"这类输出密集任务凭空失败。
        val windowTokens = if (local) 0 else capabilities(cfg, null, options).contextWindow
        // WorkBuddy 原生 provider：注入身份头 + 用最新 OAuth token 覆盖 apiKey
        val (wbKey, wbHeaders) = workBuddyExtras(cfg)
        val (traeKey, traeHeaders) = traeExtras(cfg)
        val effectiveKey = if (trae) traeKey else wbKey
        val extra = if (trae) traeHeaders else wbHeaders
        /** 每次构造都 new：适配器带「上一个 event:」的流内状态，不能跨请求共享 */
        fun adapter() = if (trae) TraeProtocolAdapter() else null
        // Trae 上游 Go struct 不认 thinking / reasoning_effort（会 4001 param is invalid）
        val enableThinking = !local && !trae && options.thinkingEnabled
        // 思考轮统一用放宽的读超时（见 CHAT_REMOTE_THINKING_TIMEOUT_MS）；本地端点另有更长超时
        val chatTimeoutMs = when {
            local -> CHAT_LOCAL_TIMEOUT_MS
            options.thinkingEnabled -> CHAT_REMOTE_THINKING_TIMEOUT_MS
            else -> CHAT_REMOTE_TIMEOUT_MS
        }
        return when (profile) {
            Profile.CHAT -> OpenAiService(
                apiKey = effectiveKey,
                model = cfg.model,
                baseUrl = cfg.baseUrl,
                readTimeoutMs = chatTimeoutMs,
                extraHeaders = extra,
                protocolAdapter = adapter(),
                conversationIdOptIn = convIdOptIn,
                contextWindowTokens = windowTokens,
                extraBody = if (local) options.localParams else null,
                thinkingEnabled = enableThinking,
                // P0-5 思考深度分档：任务轮默认 medium（闲聊/路由轮 thinking 关闭，不附带）；
                // 调用方可用 options.reasoningEffort 覆盖默认档
                reasoningEffort = if (enableThinking) {
                    options.reasoningEffort ?: REASONING_EFFORT_TASK
                } else {
                    null
                },
            )

            Profile.BACKGROUND -> OpenAiService(
                apiKey = effectiveKey,
                model = cfg.model,
                baseUrl = cfg.baseUrl,
                readTimeoutMs = BACKGROUND_TIMEOUT_MS,
                extraHeaders = extra,
                protocolAdapter = adapter(),
                conversationIdOptIn = convIdOptIn,
                contextWindowTokens = windowTokens,
            )

            Profile.SUBAGENT -> OpenAiService(
                apiKey = effectiveKey,
                model = cfg.model,
                baseUrl = cfg.baseUrl,
                extraHeaders = extra,
                protocolAdapter = adapter(),
                conversationIdOptIn = convIdOptIn,
                contextWindowTokens = windowTokens,
                // 与主对话同量级的超时：子代理是同步调用（主循环在等结论），
                // 而且它一轮里可能读一整篇网页 —— 8s 会把正常调研直接判死
                readTimeoutMs = if (local) CHAT_LOCAL_TIMEOUT_MS else CHAT_REMOTE_THINKING_TIMEOUT_MS,
                // ★ 子代理固定开思考（2026-10-01）：调研是全 Lab 最吃推理的场景（读多份资料
                //   交叉比对再下结论），且它对首字延迟不敏感（主循环在等结论，用户看到的是
                //   "过程"在走）。改造前它走默认 thinkingEnabled=false → 请求显式关思考，
                //   等于让最强 agent 档位干着最不需要动脑的活。仍按 !local 收口：本地小模型
                //   的思考由 localParams 自行调参。
                thinkingEnabled = enableThinking,
                // P0-5：子代理思考档位固定 high —— 调研要交叉比对多份资料，值得多想
                reasoningEffort = if (enableThinking) REASONING_EFFORT_SUBAGENT else null,
            )

            Profile.DIGEST -> OpenAiService(
                apiKey = effectiveKey,
                model = cfg.model,
                baseUrl = cfg.baseUrl,
                extraHeaders = extra,
                protocolAdapter = adapter(),
                conversationIdOptIn = convIdOptIn,
                contextWindowTokens = windowTokens,
                // 15s：覆盖"几千字符输入 + 几百字符摘要"的正常生成耗时（见 Profile.DIGEST 的说明）
                readTimeoutMs = DIGEST_TIMEOUT_MS,
                // 摘要是机械活：不开思考、不带调参 —— 失败可弃（本地摘要兜底）
            )
        }
    }

    // ═══════════════════ 桌宠 / dsh 契约插件的旁路统一入口 ═══════════════════

    /**
     * 桌宠旁路 OAuth 凭证保鲜（2026-11-30）。
     *
     * 背景：WorkBuddy / Trae 的 token 有有效期，`refreshIfNeeded()` 此前只在**登录卡**
     * 的 LaunchedEffect 里调；桌宠悬浮在聊天页上时不走那页，token 一过期就拿着旧值
     * 请求 → 上游 401 → 桌宠「对话没反应」。主对话链路能正常用是因为它另有刷新时机。
     *
     * 判据：
     * - 有 OAuth 凭据且已过期 → 同步刷新；刷新失败返回 false（调用方回 credential-expired，
     *   不混成 generate-error——后者会掩盖「需要重新登录」这个真实原因）；
     * - **无 OAuth 凭据**（手填 key 指向同一域名）→ 返回 true，维持原行为由上游判定，
     *   不把这类用户误杀成 credential-expired。
     * - 普通 OpenAI 兼容端点没有 OAuth 概念 → 直接 true。
     *
     * 阻塞方法（refresh 含网络），须在 IO 线程调用；两个桌宠桥已有 worker + latch 包着。
     */
    /**
     * 主对话**轮首**的 OAuth 凭证保鲜（2026-12-05）。
     *
     * 背景：WorkBuddy / Trae 的 access token 有有效期，此前 `refreshIfNeeded()` 只在
     * 登录卡的 LaunchedEffect 与桌宠 [freshPetCredential] 两处调用 —— 主对话链路从未刷新。
     * App 被杀重启后（`WorkBuddyAuth.init` 从磁盘载入的可能是已过期 token），第一轮聊天
     * 拿旧 token 请求 → 上游 401「密钥无效」，用户必须进设置页触发一次刷新才能恢复。
     * 在轮首（AiConversationService 拿到 cfg 之后）静默刷新一次，重启后首轮直接可用。
     *
     * 判据与 [freshPetCredential] 同口径：仅 OAuth provider 域名命中、且**已登录**才刷新；
     * `refreshIfNeeded` 内部只在过期/临期时才发网络请求，未过期零开销。
     * 阻塞方法（刷新含网络），须在 IO 线程调用 —— 本轮生成跑在 namedThread 上，天然满足。
     * 刷新失败只记日志，请求照发由上游 401 提示重新登录（不把网络抖动放大成"不能聊"）。
     */
    fun refreshChatCredential(ctx: Context?, cfg: AiConfig) {
        if (ctx == null) return
        runCatching {
            when {
                isWorkBuddyBase(cfg.baseUrl) ->
                    if (WorkBuddyAuth.getCredential(ctx) != null) WorkBuddyAuth.refreshIfNeeded(ctx)
                isTraeBase(cfg.baseUrl) ->
                    if (TraeAuth.getCredential(ctx) != null) TraeAuth.refreshIfNeeded(ctx)
            }
        }.onFailure { Log.w(TAG, "chat credential refresh failed: ${it.javaClass.simpleName} ${it.message?.take(80)}") }
    }

    fun freshPetCredential(ctx: Context, cfg: AiConfig): Boolean = when {
        isWorkBuddyBase(cfg.baseUrl) -> {
            if (WorkBuddyAuth.getCredential(ctx) == null) true
            else WorkBuddyAuth.refreshIfNeeded(ctx)
        }
        isTraeBase(cfg.baseUrl) -> {
            if (TraeAuth.getCredential(ctx) == null) true
            else TraeAuth.refreshIfNeeded(ctx)
        }
        else -> true
    }

    /**
     * 桌宠一句话对话的**统一入口**：凭证保鲜 + 流式请求 + CHAT 档超时 + 2 次尝试。
     *
     * 为什么收口在这里：右键菜单（[com.rokidlab.phone.store.DshPetHostBridge]）与
     * dsh ctx.llm.stream（[com.rokidlab.phone.store.DshCtxServiceBridge]）此前各自
     * `newService(DIGEST) + chatTurn(attempts=1)`，踩四个坑：
     *  1. 🚨 **非流式 `chatTurn` 会被部分 provider 直接 400 拒绝**（2026-11-30 真机日志：
     *     `hy4flash-free` 回 `code=11101 Non-stream chat request is currently not supported`，
     *     同一模型主对话正文走 `chatTurnStream` 正常）。这是「换 WorkBuddy 后桌宠不能对话」
     *     的真正病根——token 刷新/超时/重试都救不了，必须换成流式端点。
     *  2. 不走登录卡的 token 刷新 → 过期 401（见 [freshPetCredential]）；
     *  3. DIGEST 档 15s 读超时对 glm-5.x / kimi 这类带思考模型的首字太短；
     *  4. attempts=1，一次网络抖动就整轮失败。
     *
     * 故这里用 `chatTurnStream`：它把增量累积成完整 content 返回，桌宠只取最终文本，
     * 不传 onDelta（同主对话的探测轮，照样拿到完整 content）。服务端明确拒绝时由
     * `chatTurnStream` 自身判据短路重试，不会翻倍等待。
     * CHAT 档（远程 30s / 本地 180s）而非 DIGEST（15s）：桌宠气泡是用户正在等的交互，
     * 不是「失败可弃」的后台摘要。不开思考（options 默认），气泡文案不需要 reasoning。
     *
     * **所有按 dsh `/dsh-xxx-<数字>/chat` 或 ctx 契约接入的宠物皮肤共用本入口**，
     * 换皮肤、换模型配置都不需要再改桥。🚨 不要改回 `chatTurn`（非流式），会重新踩坑 1。
     *
     * @return 对话结果；`null` = provider 凭证过期且刷新失败（调用方必须回
     *   `credential-expired`，让 UI 提示重新登录）
     */
    fun petChat(ctx: Context, cfg: AiConfig, messages: JSONArray): ChatTurn? {
        if (!freshPetCredential(ctx, cfg)) {
            Log.w(TAG, "petChat: provider credential expired and refresh failed")
            return null
        }
        // 流式端点：hy4flash-free 等 provider 不支持非流式 chatTurn（真机 400）。
        // chatTurnStream 内部已累积完整 content，不传 onDelta 即可当一次性对话用。
        return newService(cfg, Profile.CHAT).chatTurnStream(
            messages, tools = null, retryAttempts = 2,
        )
    }

    /** 列模型（GET /models）：需要在保存前先探服务商，用一个临时配置即可 */
    fun listModels(baseUrl: String, apiKey: String, model: String = ""): List<String> {
        // WorkBuddy 没有 /v2/models（实测那个端点返回的是别家的模型）：
        // 走官方目录 /v3/config + /v2/enterprises/personal/models 合并（见 WorkBuddyAuth.fetchCatalog）。
        if (isWorkBuddyBase(baseUrl)) {
            return WorkBuddyAuth.fetchCatalog()
        }
        // Trae 也没有 OpenAI 的 /models：模型表在 get_detail_param（config_name 列表）
        if (isTraeBase(baseUrl)) {
            return TraeAuth.fetchModels().map { it.id }
        }
        val cfg = AiConfig(
            baseUrl = baseUrl.trim().ifBlank { "https://api.deepseek.com" },
            apiKey = apiKey.trim(),
            model = model.trim().ifBlank { "deepseek-chat" },
        )
        return newService(cfg, Profile.BACKGROUND).listModels()
    }

    // ═══════════════════ 图像能力：探测与决策 ═══════════════════

    /**
     * 实测一次图像输入能力并把结论落盘，返回更新后的能力。
     *
     * **阻塞方法，须在 IO 线程调用**（本地端点可能要几十秒——要么探一次真实推理，
     * 要么让 Ollama 加载模型）。只应由用户显式点「检测」或保存新模型时后台触发。
     *
     * 本地优先问自报（`/api/show` 免费且准确），自报答不了才去发真实请求：
     * 本地模型跑一次推理要真加载权重，代价比云端大得多。
     */
    fun probeImage(ctx: Context?, cfg: AiConfig): ModelCapabilities {
        // 探测的语义就是"我怀疑旧结论过时了" → 必须先清，否则 7 天内的旧值会盖住新结果
        CapabilityCache.clear(ctx, cfg.baseUrl, cfg.model)
        val local = isLocalBase(cfg.baseUrl)

        if (local) {
            val declared = LocalOllamaManager.refreshCapabilities(cfg.model)
            if (declared != null && declared.capabilities.isNotEmpty()) {
                Log.i(TAG, "probeImage: local model answered by /api/show, vision=${declared.supportsVision}")
                CapabilityCache.write(ctx, cfg.baseUrl, cfg.model, declared.supportsVision)
                return capabilities(cfg, ctx)
            }
        }

        val outcome = ModelCapabilityProbe.probeImage(
            cfg,
            timeoutMs = if (local) 120_000 else 20_000,
        )
        when (outcome) {
            is ModelCapabilityProbe.Outcome.Accepted ->
                CapabilityCache.write(ctx, cfg.baseUrl, cfg.model, true)

            is ModelCapabilityProbe.Outcome.Rejected ->
                CapabilityCache.write(ctx, cfg.baseUrl, cfg.model, false)

            is ModelCapabilityProbe.Outcome.Inconclusive ->
                // 探不出结论就**保持原判断**：网络问题不该被记成"这模型不吃图"
                Log.w(TAG, "probeImage inconclusive for ${cfg.model}: ${outcome.reason}")
        }
        return capabilities(cfg, ctx)
    }

    /** 失效某个模型的能力结论（换服务商/换模型/手工重探前调用） */
    fun invalidateCapability(ctx: Context?, baseUrl: String, model: String) {
        CapabilityCache.clear(ctx, baseUrl, model)
    }

    /**
     * 拍照问 AI 该走哪条识别路径 —— 把「用户猜」变成「按能力定」的唯一决策点。
     *
     * @param enabledByUser 用户在设置页里的图像理解开关
     */
    fun imageInputDecision(
        cfg: AiConfig,
        ctx: Context? = null,
        enabledByUser: Boolean,
    ): ImageInputDecision {
        if (!enabledByUser) return ImageInputDecision.SwitchOff
        val caps = capabilities(cfg, ctx)
        return if (caps.imageKnownUnsupported) ImageInputDecision.Unsupported(caps)
        else ImageInputDecision.Allow(caps)
    }
}

/**
 * 拍照问 AI 的识别路径决策。
 *
 * 为什么是三态而不是布尔：改造前消费侧只拿到 `Boolean`，于是
 * 「用户没开这个功能」和「开了但模型根本不支持」被压成同一件事（都走 OCR），
 * 用户永远不知道后者的存在 —— 他明明开了开关、还以为是功能坏了。
 * 拆出 [Unsupported] 之后，流程可以既走 OCR 又把原因**说出来**。
 */
internal sealed interface ImageInputDecision {
    /** 发图给模型（能力已确认支持，或未知但允许尝试 —— 失败会自动回退 OCR） */
    data class Allow(val capabilities: ModelCapabilities) : ImageInputDecision

    /** 用户开关未开：走 OCR，静默（这是用户自己的选择，不需要解释） */
    data object SwitchOff : ImageInputDecision

    /** 能力已确认不支持图像输入：走 OCR，并**必须告知原因**，否则用户以为功能坏了 */
    data class Unsupported(val capabilities: ModelCapabilities) : ImageInputDecision
}
