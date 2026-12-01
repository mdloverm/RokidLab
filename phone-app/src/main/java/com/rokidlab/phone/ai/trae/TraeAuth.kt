package com.rokidlab.phone.ai.trae

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.rokidlab.phone.util.HttpClient
import com.rokidlab.phone.util.SecretStore
import org.json.JSONObject

/**
 * Trae（国内版 SOLO）账号认证层（2026-11-29）。
 *
 * 协议来源：`azmiao/trae2api-web`（Go）的 `internal/{auth,upstream,server}` 与
 * `docs/RESEARCH.md` 实测笔记。与 WorkBuddy 的差异（决定了实现方式）：
 *  - **登录是浏览器 OAuth 回调**，不是设备码轮询：构造 `www.trae.cn/authorization?...`
 *    并带 `auth_callback_url=http://127.0.0.1:<port>/authorize`，浏览器授权后 302 回本机，
 *    回调 query 里直接带 `refreshToken` → 换 access token。⇒ Lab 侧需自己起 loopback 监听。
 *  - **access token 是 `Cloud-IDE-JWT` scheme**，不是 `Bearer`（见 [chatHeaders]）。
 *  - **token 轮换**：每次 ExchangeToken 都会换新的 refreshToken，必须落盘。
 *
 * ⚠️ 非官方接口，上游一改即失效；仅个人自用。所有网络方法阻塞，须在 IO 线程调用。
 */
internal object TraeAuth {
    private const val TAG = "TraeAuth"

    // ── 上游常量（RESEARCH.md §2，实测，勿改）──
    private const val CONSOLE_HOST = "https://www.trae.cn"
    private const val OAUTH_HOST = "https://api.trae.com.cn"
    private const val UG_HOST = "https://api.trae.cn"

    /** SOLO stable 的 client_id（登录 + ExchangeToken 共用） */
    private const val CLIENT_ID = "en1oxy7wnw8j9n"
    private const val APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"

    /**
     * 客户端版本头（**Trae CN IDE 3.4.2 实测量**，2026-11-29 纠正）。
     *
     * ⚠️ 原值 `0.1.52` 来自 trae2api-web（那是**旧 TRAE SOLO 客户端**的版本线）。
     * SOLO 已并入 Trae CN IDE，现役桌面版是 3.4.2 / buildId 1238630385922。
     * 版本号决定两件事：① 请求被不被判为合法客户端；② **模型可用性**
     * （社区实测：版本过低请求新模型回 `4001 param is invalid`）。
     * `X-Ide-Version-Code`（buildId）在倍率注册表里还是筛选键——用错产品会回空壳。
     */
    private const val IDE_VERSION = "3.4.2"
    private const val IDE_VERSION_CODE = "1238630385922"
    /** 目录接口专属版本码（桌面 completion.log 实测；与聊天的 buildId 不同） */
    internal const val CATALOG_IDE_VERSION_CODE = "20260212"

    private const val EP_EXCHANGE = "/cloudide/api/v3/trae/oauth/ExchangeToken"
    private const val EP_USER_INFO = "/cloudide/api/v3/trae/GetUserInfo"
    private const val EP_MODELS = "/api/ide/v1/get_detail_param"
    private const val EP_USAGE = "/trae/api/v2/pay/ide_user_ent_usage"

    /**
     * 桌面选择器的真正数据源（2026-11-29 实证）：`get_detail_param` 返回的是 Wire 全量
     * （84 个，含各分组/内部小模型），桌面 UI 的 21 个来自这个 Remote 目录接口。
     * 请求 `?functions=solo_agent`，返回 `data.list[].{function, models[]}`。
     */
    private const val REMOTE_CATALOG_URL =
        "https://solo.trae.cn/api/remote/v1/models?functions=solo_agent"

    /** 与链路一致的客户端 UA（上游按 UA/版本头判客户端合法性） */
    private const val UA = "Trae/$IDE_VERSION"

    private const val PREFS = "trae_auth"
    private const val K_ACCESS = "access"
    private const val K_REFRESH = "refresh"
    private const val K_UID = "uid"
    private const val K_NICK = "nickname"
    private const val K_ENTERPRISE = "enterprise_id"
    private const val K_MACHINE = "machine_id"
    private const val K_DEVICE = "device_id"
    private const val K_EXPIRES_AT = "expires_at"

    /** 提前 60s 视为过期（与网关 skew 同款），避免边界失效 */
    private const val REFRESH_SKEW_MS = 60_000L

    @Volatile
    private var cached: Credential? = null

    // ═══════════════════ 数据面 ═══════════════════

    data class Credential(
        val access: String,
        val refresh: String,
        val uid: String,
        val machineId: String,
        val deviceId: String,
        val expiresAtMs: Long,
        val nickname: String = "",
        val enterpriseId: String = "",
    ) {
        val expired: Boolean get() = expiresAtMs <= System.currentTimeMillis() + REFRESH_SKEW_MS
    }

    fun init(ctx: Context) {
        cached = getCredential(ctx)
    }

    fun current(): Credential? = cached

    fun cachedAccessToken(): String? = cached?.access

    /** 无 Context 读身份头（供 LlmRegistry 注入） */
    fun cachedChatHeaders(): Map<String, String> = cached?.let { chatHeaders(it) } ?: emptyMap()

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getCredential(ctx: Context): Credential? {
        val p = prefs(ctx)
        val access = SecretStore.get(p, K_ACCESS).orEmpty()
        val refresh = SecretStore.get(p, K_REFRESH).orEmpty()
        val uid = p.getString(K_UID, null).orEmpty()
        if (access.isBlank() || refresh.isBlank()) return null
        return Credential(
            access = access,
            refresh = refresh,
            uid = uid,
            machineId = p.getString(K_MACHINE, null).orEmpty(),
            deviceId = p.getString(K_DEVICE, null).orEmpty(),
            expiresAtMs = p.getLong(K_EXPIRES_AT, 0L),
            nickname = p.getString(K_NICK, null).orEmpty(),
            enterpriseId = p.getString(K_ENTERPRISE, null).orEmpty(),
        )
    }

    fun saveCredential(ctx: Context, c: Credential) {
        val p = prefs(ctx)
        p.edit()
            .putString(K_UID, c.uid)
            .putString(K_NICK, c.nickname)
            .putString(K_ENTERPRISE, c.enterpriseId)
            .putString(K_MACHINE, c.machineId)
            .putString(K_DEVICE, c.deviceId)
            .putLong(K_EXPIRES_AT, c.expiresAtMs)
            .apply()
        SecretStore.put(p, K_ACCESS, c.access)
        SecretStore.put(p, K_REFRESH, c.refresh)
        cached = c
    }

    fun clear(ctx: Context) {
        val p = prefs(ctx)
        p.edit().clear().apply()
        SecretStore.put(p, K_ACCESS, null)
        SecretStore.put(p, K_REFRESH, null)
        cached = null
    }

    fun isLoggedIn(ctx: Context): Boolean = getCredential(ctx) != null

    // ═══════════════════ 登录：URL 构造 + 回调解析（纯函数，可单测）═══════════════════

    /**
     * 构造授权 URL（复刻 trae2api-web `BuildLoginURL` 的参数集）。
     *
     * @param callbackUrl 授权成功后浏览器被重定向到的本机地址，如
     *   `http://127.0.0.1:17864/authorize` —— 回调把 refreshToken 直接放在 query 里。
     */
    internal fun buildLoginUrl(machineId: String, deviceId: String, callbackUrl: String): String {
        val pairs = mutableListOf(
            "login_version" to "1",
            "auth_from" to "solo",
            "login_channel" to "native_ide",
            "plugin_version" to "2.3.62834",
            "auth_type" to "local",
            "client_id" to CLIENT_ID,
            "redirect" to "0",
            // login_trace_id 用 machine+device 尾部派生（上游只要求非空 hex16）
            "login_trace_id" to traceId(machineId, deviceId),
            "auth_callback_url" to callbackUrl,
            "machine_id" to machineId,
            "device_id" to deviceId,
            "x_device_id" to deviceId,
            "x_machine_id" to machineId,
            "x_device_brand" to "PC",
            "x_device_type" to "PC",
            "x_os_version" to "1.0",
            "x_app_version" to IDE_VERSION,
            "x_app_type" to "stable",
        )
        val query = pairs.joinToString("&") { (k, v) -> "$k=${encode(v)}" }
        return "$CONSOLE_HOST/authorization?$query"
    }

    /** 登录回调解析结果 */
    data class CallbackInfo(
        val refreshToken: String,
        val accessToken: String,   // 无 refreshToken 时的 userJwt 兜底
        val uid: String,
        val nickname: String,
        val enterpriseId: String,
        val expiresAtMs: Long,
    )

    /**
     * 纯函数：解析回调链接。形如
     * `http://127.0.0.1:17864/authorize?refreshToken=…&userInfo={…}&userJwt={…}`。
     *
     * ⚠️ `userInfo` / `userJwt` 是 URL 编码的 JSON，且上游常做**双重编码**，
     * 所以要「先解一层、解不出再原样」两次尝试（Go 版 parseJSONParam 同款）。
     */
    internal fun parseCallback(rawUrl: String): CallbackInfo? {
        val query = rawUrl.trim().substringAfter('?', "").ifBlank { return null }
        val params = parseQuery(query)

        // refreshToken 优先；缺失回退 userJwt.RefreshToken；再缺则用 userJwt.Token 兜底
        var refresh = params["refreshToken"].orEmpty()
        val userInfo = jsonParam(params["userInfo"])
        val userJwt = jsonParam(params["userJwt"])
        if (refresh.isBlank()) refresh = userJwt?.optString("RefreshToken").orEmpty()

        var access = ""
        var expiresAtMs = 0L
        if (refresh.isBlank()) {
            access = userJwt?.optString("Token").orEmpty()
            if (access.isBlank()) return null
            expiresAtMs = normalizeExpire(userJwt?.optLong("TokenExpireAt") ?: 0L) * 1000L
        }
        return CallbackInfo(
            refreshToken = refresh,
            accessToken = access,
            uid = userInfo?.opt("UserID")?.toString().orEmpty(),
            nickname = userInfo?.optString("ScreenName").orEmpty(),
            // ⚠️ 回调字段名是 TenantID（不是 enterpriseId）
            enterpriseId = userInfo?.opt("TenantID")?.toString().orEmpty(),
            expiresAtMs = expiresAtMs,
        )
    }

    // ═══════════════════ 登录后：换 token / 拉用户信息（阻塞）═══════════════════

    /**
     * 用 refreshToken 换 access token（**refreshToken 会被轮换**，调用方必须落盘）。
     * @return (access, 新 refresh, 过期毫秒)
     */
    internal fun exchangeToken(refresh: String): Triple<String, String, Long> {
        val body = JSONObject()
            .put("ClientID", CLIENT_ID)
            .put("RefreshToken", refresh)
            .put("ClientSecret", "-")
            .put("UserID", "")
        val text = HttpClient.postString(
            url = "$OAUTH_HOST$EP_EXCHANGE",
            body = body.toString(),
            headers = oauthHeaders(),
            connectTimeout = 12_000,
            readTimeout = 20_000,
        )
        val r = JSONObject(text).optJSONObject("Result")
            ?: throw IllegalStateException("ExchangeToken 无 Result：${text.take(120)}")
        val token = r.optString("Token").ifBlank {
            throw IllegalStateException("ExchangeToken 未返回 Token（可能 refreshToken 已失效，需重新登录）")
        }
        val nextRefresh = r.optString("RefreshToken").ifBlank { refresh }
        val expAt = r.optLong("TokenExpireAt", 0L)
        val expDur = r.optLong("TokenExpireDuration", 0L)
        val expiresAtMs = when {
            expAt > 0 && normalizeExpire(expAt) * 1000L > System.currentTimeMillis() ->
                normalizeExpire(expAt) * 1000L
            expDur > 0 -> System.currentTimeMillis() + expDur * 1000L
            else -> System.currentTimeMillis() + 3600_000L
        }
        return Triple(token, nextRefresh, expiresAtMs)
    }

    /** 查账号信息（uid / 昵称 / 企业）；失败返回空三元组（不阻断登录：uid 可有可无） */
    internal fun fetchUserInfo(access: String): Triple<String, String, String> = try {
        val text = HttpClient.postString(
            url = "$OAUTH_HOST$EP_USER_INFO",
            body = JSONObject().put("ReqSource", "IDE").put("IDEVersion", IDE_VERSION).toString(),
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "User-Agent" to UA,
                "X-Cloudide-Token" to access,
            ),
            connectTimeout = 12_000,
            readTimeout = 20_000,
        )
        val root = JSONObject(text)
        val r = root.optJSONObject("Result") ?: root.optJSONObject("Data") ?: root
        Triple(
            r.opt("UserID")?.toString().orEmpty(),
            r.optString("ScreenName").orEmpty(),
            r.opt("TenantID")?.toString().orEmpty(),
        )
    } catch (e: Exception) {
        Log.w(TAG, "fetchUserInfo failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
        Triple("", "", "")
    }

    /** 刷新 access token（阻塞）。成功→落盘返回 true；失败→false，由上层提示重新登录 */
    fun refresh(ctx: Context): Boolean {
        val old = getCredential(ctx) ?: return false
        return try {
            val (access, nextRefresh, expiresAtMs) = exchangeToken(old.refresh)
            saveCredential(ctx, old.copy(access = access, refresh = nextRefresh, expiresAtMs = expiresAtMs))
            Log.i(TAG, "refresh ok, uid=${old.uid.take(8)}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "refresh failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            false
        }
    }

    fun refreshIfNeeded(ctx: Context): Boolean {
        val c = getCredential(ctx) ?: return false
        return if (c.expired) refresh(ctx) else true
    }

    // ═══════════════════ 请求头（纯函数）═══════════════════

    /**
     * 聊天 / 目录请求头。⚠️ `Authorization` 用 **Cloud-IDE-JWT** scheme（不是 Bearer），
     * 由 [com.rokidlab.phone.ai.OpenAiService] 的 extraHeaders 覆盖 —— 见其 headers 处的注释。
     */
    fun chatHeaders(c: Credential): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("User-Agent", UA)
        put("Authorization", "Cloud-IDE-JWT ${c.access}")
        put("X-Cloudide-Token", c.access)
        put("X-Ide-Token", c.access)
        if (c.uid.isNotBlank()) put("X-Uid", c.uid)
        put("X-App-Id", APP_ID)
        put("X-App-Version", "default")
        put("X-Ide-Version", IDE_VERSION)
        put("X-Ide-Version-Code", IDE_VERSION_CODE)
        put("X-App-Version-Code", IDE_VERSION_CODE)
        put("X-Ide-Version-Type", "stable")
        put("X-Device-Type", "windows")
        put("X-OS-Version", "Windows 11 Pro")
        put("X-Device-Brand", "83DG")
        put("Request-Traffic-Type", "prod")
        if (c.machineId.isNotBlank()) put("X-Machine-Id", c.machineId)
        if (c.deviceId.isNotBlank()) put("X-Device-Id", c.deviceId)
    }

    /**
     * 目录（get_detail_param）专用请求头 —— 与桌面 Trae CN 3.4.2 实测请求逐项对齐
     * （2026-11-29 completion.log 抓取）。⚠️ **不能复用 [chatHeaders]**：目录接口按
     * `x-ide-version-code` 决定返回哪个模型桶，聊天用的 buildId（1238630385922）在此接口
     * 不被识别 ⇒ 上游回落返回**全量 84 个**（用户看到"多出 50 多个"的根因）。
     * 桌面目录请求的特征：code=20260212、x-plugin-channel=icube-ai、**无** X-Uid /
     * Request-Traffic-Type / X-App-Version，`X-OS-Version` 用 URL 编码。
     */
    internal fun catalogHeaders(c: Credential): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("User-Agent", UA)
        put("Authorization", "Cloud-IDE-JWT ${c.access}")
        put("X-Cloudide-Token", c.access)
        put("X-Ide-Token", c.access)
        put("X-App-Id", APP_ID)
        put("x-plugin-channel", "icube-ai")
        put("x-ide-version-code", CATALOG_IDE_VERSION_CODE)
        put("X-Ide-Version", IDE_VERSION)
        put("X-Device-Cpu", "Intel")
        put("X-Device-Type", "windows")
        put("X-Os-Version", "Windows%2010%20Enterprise%20LTSC%202021")
        put("X-Device-Brand", "Default%20string")
        if (c.machineId.isNotBlank()) put("X-Machine-Id", c.machineId)
        if (c.deviceId.isNotBlank()) put("X-Device-Id", c.deviceId)
    }

    /** Remote 目录请求头（dsh-connect-trae 实测 CN 口径，x-trae-client-type=web） */
    internal fun remoteCatalogHeaders(c: Credential): Map<String, String> = mapOf(
        "Authorization" to "Cloud-IDE-JWT ${c.access}",
        "Content-Type" to "application/json",
        "x-trae-client-type" to "web",
        "x-trae-user-timezone" to "Asia/Shanghai",
        "x-preferenced-language" to "zh-cn",
        "Referer" to "https://solo.trae.cn/",
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
    )

    private fun oauthHeaders(): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "application/json",
        "User-Agent" to UA,
    )

    // ═══════════════════ 模型目录 ═══════════════════

    data class ModelEntry(val id: String, val name: String?, val rate: Double? = null)

    /**
     * 桌面 Trae CN 3.4.2 选择器快照（2026-11-29 从 state.vscdb 的
     * `<uid>:AI.agent.model.model_list_map` → `solo_agent` 实取，24 项逐项照抄）。
     *
     * 这是**列表唯一权威**（不只是断网兜底）：上游 `get_detail_param` 返回全量 50+，
     * 桌面端二次过滤才显示这 24 个，直接展示上游列表会多出 50 多个。联网仅刷新倍率/显示名。
     * ⚠️ 上游上新需更新此快照。`rate=null` 表示上游未声明倍率（不补 1、不猜值）。
     */
    private val DESKTOP_MODEL_SNAPSHOT = listOf(
        ModelEntry("Doubao-Seed-2.1-Turbo", "Seed-2.1-Turbo", 0.2),
        ModelEntry("Doubao-Seed-2.1-Pro", "Seed-2.1-Pro-0915", 0.8),
        ModelEntry("Doubao-Seed-Evolving", "Seed-Evolving", 0.8),
        ModelEntry("Doubao-Seed-Code", "Seed-Code", 0.06),
        ModelEntry("glm-5.4", "GLM-5.4", 0.78),
        ModelEntry("glm-5.3-flash", "GLM-5.3-Flash", 0.08),
        ModelEntry("glm-5.3-flashx", "GLM-5.3-FlashX", 0.31),
        ModelEntry("glm-5.3", "GLM-5.3", 0.78),
        ModelEntry("deepseek-v4.1-flash", "DeepSeek-V4.1-Flash", 0.06),
        ModelEntry("DeepSeek-V4-Pro-Official", "DeepSeek-V4-Pro", 0.72),
        ModelEntry("kimi-k3.1-pro-highspeed", "Kimi-K3.1-Pro-Highspeed", 1.91),
        ModelEntry("kimi-k3.1-pro", "Kimi-K3.1-Pro", 1.2),
        ModelEntry("kimi-k3", "Kimi-K3", 1.83),
        ModelEntry("mimo-v2.6-flash", "MiMo-V2.6-Flash", 0.06),
        ModelEntry("mimo-v2.6-pro", "MiMo-V2.6-Pro", 0.15),
        ModelEntry("minimax-m3.1-flash", "MiniMax-M3.1-Flash", 0.09),
        ModelEntry("minimax-m3", "MiniMax-M3", 0.26),
        ModelEntry("step-5-preview", "Step-5-Preview", 0.48),
        ModelEntry("qwen4-max", "Qwen4-Max", 0.69),
        ModelEntry("qwen3.8-flash", "Qwen3.8-Flash", 0.08),
        ModelEntry("qwen3.8-max", "Qwen3.8-Max", 1.5),
        // 以下 3 项是 BYOK（config_source=3，is_preset=false），桌面缓存里同样在选择器内：
        // DeepSeek-V4-Pro 与上面的 Official 显示名相同但 id 不同，桌面确实两条都列出。
        ModelEntry("deepseek//deepseek-v4-pro", "DeepSeek-V4-Pro", null),
        ModelEntry("deepseek//deepseek-v4-flash", "DeepSeek-V4-Flash", null),
        ModelEntry("deepseek//deepseek-chat", "deepseek/deepseek-chat", null),
    )

    /**
     * 拉取桌面选择器可见的模型目录（阻塞）。
     *
     * 🚨 唯一数据源 = `solo_agent` 单组（2026-11-29 桌面缓存实证纠正）：
     * 桌面 Trae CN 的 state.vscdb 里 `<uid>:AI.agent.model.model_list_map` 的 `solo_agent`
     * 数组就是用户真正看到的选择器（24 个模型）。早前误做成
     * `solo_agent`+`chat_v3`+`builder_v3` 三组并集——那两个是别的 profile 的桶，
     * 同批模型重复出现 ⇒ 用户反馈"很多重复的"。现在只查 [TraeProtocolAdapter.FUNCTION] 单组。
     *
     * 顺序即上游下发顺序（= 官方顺序），不重排。上游空/失败时用 [DESKTOP_MODEL_SNAPSHOT] 兜底，
     * 保证面板永远有和桌面一致的可选项（不会因为一次网络抖动就只剩一个在用模型）。
     */
    fun fetchModels(): List<ModelEntry> {
        val c = cached ?: return DESKTOP_MODEL_SNAPSHOT
        // 🚨 唯一数据源 = Remote 目录 solo.trae.cn/api/remote/v1/models（2026-11-29 实证）：
        //   get_detail_param 是 Wire 全量 84 个（含别的分组/内部小模型），桌面 UI 显示的
        //   ~21 个来自这个 Remote 目录的 solo_agent 分组。之前用 Wire 才多出 50 多个。
        val live = runCatching {
            val text = HttpClient.getString(
                url = REMOTE_CATALOG_URL,
                headers = remoteCatalogHeaders(c),
                connectTimeout = 12_000,
                readTimeout = 15_000,
            )
            parseRemoteModels(text)
        }.getOrElse { e ->
            Log.w(TAG, "fetchModels(remote) failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            emptyList()
        }
        Log.i(TAG, "fetchModels: remote solo_agent live=${live.size} " + live.take(6).joinToString { it.id })
        // Remote 空（受限网络常见）时退回 Wire + 桌面快照，保证面板不空。
        return live.ifEmpty { DESKTOP_MODEL_SNAPSHOT }
    }

    /**
     * 纯函数：解析 Remote 目录 `{data:{list:[{function, models:[...]}]}}`，只取
     * `function=solo_agent` 那一组。每行字段与桌面缓存一致：`name`（= 请求 id）、
     * `display_name`（显示名）、`features`（JSON 字符串）里的 `consumption_rate.data.rate`。
     */
    internal fun parseRemoteModels(json: String): List<ModelEntry> = try {
        val root = JSONObject(json)
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<ModelEntry>()
        for (i in 0 until list.length()) {
            val group = list.optJSONObject(i) ?: continue
            if (group.optString("function") != TraeProtocolAdapter.FUNCTION) continue
            val models = group.optJSONArray("models") ?: continue
            for (j in 0 until models.length()) {
                val row = models.optJSONObject(j) ?: continue
                val id = row.optString("name").takeIf { it.isNotBlank() } ?: continue
                val name = row.optString("display_name").takeIf { it.isNotBlank() }
                out.add(ModelEntry(id, name, rateOf(row)))
            }
        }
        out
    } catch (e: Exception) {
        Log.w(TAG, "parseRemoteModels failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
        emptyList()
    }

    /**
     * 纯函数：把上游实时列表并入桌面快照白名单——**列表以快照为准**，只刷新倍率/显示名。
     * 上游多返回的项一律丢弃（那是全量配置，不是桌面选择器）。
     */
    internal fun mergeWithSnapshot(live: List<ModelEntry>): List<ModelEntry> {
        val byId = live.associateBy { it.id }
        return DESKTOP_MODEL_SNAPSHOT.map { snap ->
            val fresh = byId[snap.id] ?: return@map snap
            snap.copy(
                name = fresh.name?.takeIf { it.isNotBlank() } ?: snap.name,
                rate = fresh.rate ?: snap.rate,
            )
        }
    }

    /** 单个 function 分组的模型表（`POST /api/ide/v1/get_detail_param`） */
    private fun fetchModelsOfFunction(c: Credential, function: String): List<ModelEntry> {
        val body = JSONObject().put("function", function).put("need_prompt", false).put("poly_prompt", true)
        // 上游 Go struct 需要这些键存在（显式 null），缺了会解析异常
        body.put("config_names", JSONObject.NULL)
        body.put("current_config_info", JSONObject.NULL)
        body.put("mode_type", JSONObject.NULL)
        body.put("agent_type", JSONObject.NULL)

        val text = HttpClient.postString(
            url = TraeProtocolAdapter.AGENT_HOST + EP_MODELS,
            body = body.toString(),
            headers = catalogHeaders(c),
            connectTimeout = 12_000,
            readTimeout = 15_000,
        )
        return parseModels(text)
    }

    /**
     * 纯函数：解析 get_detail_param 的模型表（id / 显示名 / 积分倍率）。
     * 顺序即上游下发顺序（= 官方选择器顺序），不重排。
     */
    internal fun parseModels(json: String): List<ModelEntry> = try {
        val arr = JSONObject(json).optJSONArray("config_info_list") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val cfg = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = cfg.optString("config_name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            // 显示名两处都认（2026-11-29 桌面缓存实证）：
            //  - 上游 get_detail_param 原始结构：display_config.display_name（Go struct 逆向）
            //  - 桌面 state.vscdb 缓存 / 部分上游响应：顶层 display_name
            // 只认前者会在顶层结构下退化成直接显示 id（用户看到 glm-5.4 而非 GLM-5.4）。
            val name = cfg.optJSONObject("display_config")?.optString("display_name")
                ?.takeIf { it.isNotBlank() }
                ?: cfg.optString("display_name").takeIf { it.isNotBlank() }
            ModelEntry(
                id = id,
                name = name,
                rate = rateOf(cfg),
            )
        }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * 纯函数：抽**积分消耗倍率**（官方 UI 里模型名后的 `0.8x`，= 用该模型扣积分的倍数）。
     *
     * 上游把倍率埋在 **JSON 字符串**字段里，不在顶层（社区实测，2026-10）：
     *  - 国内版：`features.consumption_rate.data.rate`（如 0.8）
     *  - 国际版：`cost.data.manual_usage`（`1` = 原价）
     * 承载字段本身有两种写法（`features` / `display_contact_config`），且值可能是对象
     * 也可能是 JSON 字符串 ⇒ 两种形态、两个位置都试，取第一个能解析出的。
     *
     * ⚠️ 返回 null 表示**上游未声明**（个别实验模型），调用方不得补 1 或猜值——
     * 「未声明」和「×1」是两件事，混了就会显示官方从没写过的倍率。
     */
    internal fun rateOf(row: JSONObject): Double? {
        for (key in listOf("features", "display_contact_config")) {
            val blob = asObject(row.opt(key)) ?: continue
            blob.optJSONObject("consumption_rate")?.optJSONObject("data")
                ?.optDouble("rate", -1.0)?.takeIf { it >= 0 }?.let { return it }
            blob.optJSONObject("cost")?.optJSONObject("data")
                ?.optDouble("manual_usage", -1.0)?.takeIf { it >= 0 }?.let { return it }
        }
        return null
    }

    /** JSON 字段可能给对象，也可能给「JSON 字符串」（上游两种写法都出现过） */
    private fun asObject(v: Any?): JSONObject? = when (v) {
        is JSONObject -> v
        is String -> runCatching { JSONObject(v) }.getOrNull()
        else -> null
    }

    // ═══════════════════ 积分 ═══════════════════

    /**
     * 查询积分余量（阻塞）。聚合 `user_entitlement_pack_list` 的
     * `credits_limit - usage.credits_amount`。
     *
     * ⚠️ 口径提醒（RESEARCH.md §3）：这个聚合**含 work 包**，不等于 SOLO 通道真实可用额度
     * （SOLO 看 `notify_usage.cn_credits_remain_info.ide_credits`，只在对话流里下发）。
     * 面板上按「总积分」展示，不做通道细分。取不到返回 null（绝不编 0）。
     */
    fun queryCredits(): Int? {
        val c = cached ?: return null
        return try {
            val text = HttpClient.postString(
                url = UG_HOST + EP_USAGE,
                body = "{}",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "User-Agent" to UA,
                    "Authorization" to "Cloud-IDE-JWT ${c.access}",
                    "X-User-Region" to "CN",
                    "X-Device-Id" to c.deviceId,
                ),
                connectTimeout = 12_000,
                readTimeout = 15_000,
            )
            parseCredits(text)
        } catch (e: Exception) {
            Log.w(TAG, "queryCredits failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            null
        }
    }

    /** 纯函数：解析积分余量；读不到返回 null */
    internal fun parseCredits(json: String): Int? = try {
        val packs = JSONObject(json).optJSONArray("user_entitlement_pack_list") ?: return null
        var remain = 0
        var found = false
        for (i in 0 until packs.length()) {
            val p = packs.optJSONObject(i) ?: continue
            val limit = p.optJSONObject("entitlement_base_info")
                ?.optJSONObject("quota")?.optLong("credits_limit", 0L) ?: 0L
            if (limit <= 0) continue
            val used = p.optJSONObject("usage")?.optDouble("credits_amount", 0.0) ?: 0.0
            remain += (limit - used).toInt().coerceAtLeast(0)
            found = true
        }
        if (found) remain else null
    } catch (e: Exception) {
        null
    }

    // ═══════════════════ 纯函数工具 ═══════════════════

    /** 生成 hex32（16 字节）机器码/设备码；与登录时那对必须一致，故随凭据落盘 */
    internal fun randomHex16(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** login_trace_id：machine+device 拼接收尾 16 字符（Go 版 machineTraceID 同款） */
    internal fun traceId(machineId: String, deviceId: String): String {
        val h = machineId + deviceId
        return if (h.length >= 16) h.takeLast(16) else h.padStart(16, '0')
    }

    /** TokenExpireAt 毫秒 → 秒（>1e12 视为毫秒） */
    internal fun normalizeExpire(v: Long): Long = if (v > 1_000_000_000_000L) v / 1000 else v

    /** 解析 URL query（不做多层解码；JSON 参数由 [jsonParam] 单独处理） */
    internal fun parseQuery(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in query.split("&")) {
            if (part.isBlank()) continue
            // ⚠️ 不能写 `ifBlank { continue }`：continue 在 inline lambda 里是实验特性（编译不过）
            val k = part.substringBefore('=', "")
            if (k.isBlank()) continue
            val v = part.substringAfter('=', "")
            out[k] = decode(v)
        }
        return out
    }

    /** URL 编码 JSON 参数：先直接解析；失败再解一层（上游双重编码） */
    internal fun jsonParam(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        val candidates = listOf(raw, decode(raw))
        for (c in candidates) {
            try {
                return JSONObject(c)
            } catch (_: Exception) {
                // 试下一个
            }
        }
        return null
    }

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private fun decode(s: String): String = try {
        java.net.URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }
}
