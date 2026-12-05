package com.rokidlab.phone.ai.workbuddy

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.rokidlab.phone.util.HttpClient
import com.rokidlab.phone.util.SecretStore
import org.json.JSONObject

/**
 * WorkBuddy 账号认证层（原生 provider 方案，2026-11-29）。
 *
 * 背景：DSH 已撤、纯净 Lab 要用 WorkBuddy 的模型和积分，且不依赖电脑 / proot 网关。
 * 本类把网关 `Ianzhyh/workbuddy-to-dsh` 里**已真机验证过**的私有协议照搬到 Kotlin：
 *  - 登录：`POST /v2/plugin/auth/state` → 浏览器开 `authUrl` → 轮询 `GET /v2/plugin/auth/token?state=`
 *    → `GET /v2/plugin/login/account?state=` 拿 uid（非标准 OAuth，无 client_id/secret）。
 *  - 刷新：`POST /v2/plugin/auth/token/refresh`，带 `X-Refresh-Token` + `X-Auth-Refresh-Source: workbuddy`。
 *  - 身份头：聊天/目录请求要带 CLI/CodeBuddy 三元组，否则被渠道网关 11128 拒。
 *
 * ⚠️ 这些是 WorkBuddy 客户端内部接口，**非官方**，上游一改就失效；仅个人自用。
 * 协议细节固化在 [Ianzhyh/workbuddy-to-dsh: bridge/workbuddy-bridge.mjs]（已验证，勿凭空改）。
 *
 * 职责边界：
 *  - [WorkBuddyAuth] 只管「拿 token / 存 token / 刷 token / 造身份头」，不碰网络聊天（那是 OpenAiService）。
 *  - 存储：access/refresh token 走 [SecretStore]（Keystore AES-GCM），uid/domain/过期时间明文存 prefs。
 *  - 所有方法可在 IO 线程调用（含网络）；[authHeaders] / [chatHeaders] 是纯函数、可在主线程调用。
 */
internal object WorkBuddyAuth {
    private const val TAG = "WorkBuddyAuth"

    /** 国内版常量（取自网关 loginRegionConfig('cn')，2026-11-29 实测） */
    private const val LOGIN_BASE = "https://www.workbuddy.cn"
    private const val LOGIN_ORIGIN = "https://www.codebuddy.cn"
    private const val CHAT_ENDPOINT = "https://copilot.tencent.com"
    private const val LOGIN_UA = "CLI/2.63.2 CodeBuddy/2.63.2"
    private const val APP_VERSION = "5.9.3"
    private const val CLI_VERSION = "2.165.0"

    /** WorkBuddy 的 chat baseUrl（写进 AiConfig.baseUrl；OpenAiService 会拼 /chat/completions） */
    const val CHAT_BASE_URL = "$CHAT_ENDPOINT/v2"

    /** 默认模型（工具调用最稳，网关 config.mjs 实测口径） */
    const val DEFAULT_MODEL = "glm-5.3"

    /** 是否在登录轮询中：登录态缓存的键前缀 */
    private const val PREFS = "workbuddy_auth"
    private const val K_ACCESS = "access"
    private const val K_REFRESH = "refresh"
    private const val K_UID = "uid"
    private const val K_DOMAIN = "domain"
    private const val K_EXPIRES_AT = "expires_at"
    private const val K_ENTERPRISE_ID = "enterprise_id"

    /** 刷新提前量：过期前 60s 就刷新，避免边界失效（网关 REFRESH_SKEW_MS 同款） */
    private const val REFRESH_SKEW_MS = 60_000L

    /** 积分查询的 body 模板（时间范围按网关 now ~ now+3185136e6 毫秒≈36.8 天动态填） */
    private fun quotaBody(): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
        val now = java.util.Date()
        val end = java.util.Date(now.time + 3_185_136_000L)
        return org.json.JSONObject().apply {
            put("PageNumber", 1)
            put("PageSize", 100)
            put("ProductCode", "p_tcaca")
            put("Status", org.json.JSONArray().put(0).put(3))
            put("PackageEndTimeRangeBegin", fmt.format(now))
            put("PackageEndTimeRangeEnd", fmt.format(end))
        }.toString()
    }

    /**
     * 内存缓存凭据：LlmRegistry.newService 没有 Context 参数，无法每次读 prefs。
     * 由 LabApplication.onCreate 与 saveCredential/refresh 同步；进程内身份头读取零 Context。
     * 注意：token 在内存里本就是明文（SecretStore 的契约），这里不额外扩大暴露面。
     */
    @Volatile
    private var cached: Credential? = null

    /** 启动期绑定（LabApplication.onCreate）：从磁盘载入凭据到内存缓存 */
    fun init(ctx: Context) {
        cached = getCredential(ctx)
    }

    /** 无 Context 读身份头（供 LlmRegistry 注入；未登录/非 WB 返回空） */
    fun cachedChatHeaders(): Map<String, String> = cached?.let { chatHeaders(it) } ?: emptyMap()

    /** 当前缓存的 access token（无 Context，供 LlmRegistry 覆盖 apiKey） */
    fun cachedAccessToken(): String? = cached?.access

    /** 当前缓存凭据（无 Context，供模型目录/积分查询用；未登录返回 null） */
    fun current(): Credential? = cached

    // ═══════════════════ 凭据数据面 ═══════════════════

    data class Credential(
        val access: String,
        val refresh: String,
        val uid: String,
        val domain: String,
        val expiresAtMs: Long,
        val enterpriseId: String = "",
    ) {
        val expired: Boolean get() = expiresAtMs <= System.currentTimeMillis() + REFRESH_SKEW_MS
    }

    data class LoginState(
        val state: String,
        val authUrl: String,
        val expiresAtMs: Long,
    )

    sealed interface LoginResult {
        data class Pending(val retryAfterMs: Long = 0) : LoginResult
        data class Ready(val credential: Credential) : LoginResult
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 读取已保存凭据；token 走 Keystore 解密。任一键缺失返回 null（半成品不算登录） */
    fun getCredential(ctx: Context): Credential? {
        val p = prefs(ctx)
        val access = SecretStore.get(p, K_ACCESS).orEmpty()
        val refresh = SecretStore.get(p, K_REFRESH).orEmpty()
        val uid = p.getString(K_UID, null).orEmpty()
        if (access.isBlank() || refresh.isBlank() || uid.isBlank()) return null
        return Credential(
            access = access,
            refresh = refresh,
            uid = uid,
            domain = p.getString(K_DOMAIN, null).orEmpty().ifBlank { "www.codebuddy.cn" },
            expiresAtMs = p.getLong(K_EXPIRES_AT, 0L),
            enterpriseId = p.getString(K_ENTERPRISE_ID, null).orEmpty(),
        )
    }

    fun saveCredential(ctx: Context, c: Credential) {
        val p = prefs(ctx)
        p.edit()
            .putString(K_UID, c.uid)
            .putString(K_DOMAIN, c.domain)
            .putLong(K_EXPIRES_AT, c.expiresAtMs)
            .putString(K_ENTERPRISE_ID, c.enterpriseId)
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

    // ═══════════════════ Step 1: 发起登录 ═══════════════════

    /**
     * 发起设备登录，返回给浏览器打开的 authUrl + state。
     * 阻塞方法，须在 IO 线程调用。
     */
    fun startLogin(): LoginState {
        val url = "$LOGIN_BASE/v2/plugin/auth/state?platform=workbuddy"
        val text = HttpClient.postString(
            url = url,
            body = "{}",
            headers = loginHeaders(),
            connectTimeout = 12_000,
            readTimeout = 20_000,
        )
        val parsed = JSONObject(text)
        require(parsed.optInt("code", -1) == 0) {
            "login state rejected: ${parsed.optString("msg", text.take(120))}"
        }
        val data = parsed.optJSONObject("data")
            ?: error("login state response has no data")
        val state = data.optString("state").ifBlank { error("login state has no state") }
        val authUrl = data.optString("authUrl").ifBlank { error("login state has no authUrl") }
        // 加 loginSessionId 兜底（网关同款：上游个别渠道缺这个参数会卡在登录页）
        val finalUrl = buildAuthUrl(authUrl)
        return LoginState(
            state = state,
            authUrl = finalUrl,
            expiresAtMs = System.currentTimeMillis() + LOGIN_STATE_TTL_MS,
        )
    }

    /** 登录 state 的 TTL（网关 LOGIN_STATE_TTL_MS） */
    private const val LOGIN_STATE_TTL_MS = 5 * 60_000L

    /** 纯函数：给 authUrl 补 loginSessionId（缺则补一个随机 uuid） */
    internal fun buildAuthUrl(authUrl: String, sessionId: String = randomUuid()): String {
        return try {
            val query = java.net.URI(authUrl).query.orEmpty()
            val hasSessionId = query.split("&").any { it.startsWith("loginSessionId=") }
            if (hasSessionId) return authUrl
            authUrl + (if (authUrl.contains("?")) "&" else "?") + "loginSessionId=$sessionId"
        } catch (e: Exception) {
            authUrl
        }
    }

    // ═══════════════════ Step 2: 轮询登录结果 ═══════════════════

    /**
     * 轮询一次登录结果。阻塞方法，须在 IO 线程调用。
     * - 上游回 `code=11217` 或 msg 含 "login ing" → [LoginResult.Pending]
     * - 拿到 token → 顺带取 uid，组装 [Credential] 但不落盘（由调用方决定是否保存）
     */
    fun pollLogin(state: String): LoginResult {
        val url = "$LOGIN_BASE/v2/plugin/auth/token?state=${encode(state)}"
        val text = HttpClient.getString(
            url = url,
            headers = loginHeaders(),
            connectTimeout = 12_000,
            readTimeout = 20_000,
        )
        val parsed = JSONObject(text)
        val code = parsed.optInt("code", -1)
        val msg = parsed.optString("msg", "")
        if (code == 11217 || msg.contains("login ing", ignoreCase = true)) {
            return LoginResult.Pending()
        }
        if (code != 0) {
            throw IllegalStateException("login token rejected: $code ${msg.take(120)}")
        }
        val d = parsed.optJSONObject("data")
            ?: error("login token response has no data")
        val access = d.optString("accessToken").ifBlank { error("no accessToken") }
        val refresh = d.optString("refreshToken").ifBlank { error("no refreshToken") }
        val expiresIn = d.optInt("expiresIn", 0)
        val domain = d.optString("domain").ifBlank { "www.codebuddy.cn" }

        // uid 必须拿：上游每次调用都要 X-User-Id，拿不到就是不可用凭据
        val acctText = HttpClient.getString(
            url = "$LOGIN_BASE/v2/plugin/login/account?state=${encode(state)}",
            headers = loginHeaders(access),
            connectTimeout = 12_000,
            readTimeout = 20_000,
        )
        val acct = JSONObject(acctText)
        val uid = acct.optJSONObject("data")?.optString("uid").orEmpty()
            .ifBlank { error("login completed but upstream returned no uid") }

        return LoginResult.Ready(
            Credential(
                access = access,
                refresh = refresh,
                uid = uid,
                domain = domain,
                expiresAtMs = expiryFromToken(access, expiresIn),
            ),
        )
    }

    // ═══════════════════ Step 3: 刷新 token ═══════════════════

    /**
     * 刷新 access token。阻塞方法，须在 IO 线程调用。
     * 成功→保存新凭据并返回 true；失败→清凭据返回 false（让用户重新登录）。
     */
    fun refresh(ctx: Context): Boolean {
        val old = getCredential(ctx) ?: return false
        val headers = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/plain, */*",
            "X-Requested-With" to "XMLHttpRequest",
            "User-Agent" to LOGIN_UA,
            "Origin" to LOGIN_ORIGIN,
            "Referer" to "$LOGIN_ORIGIN/",
            "X-Refresh-Token" to old.refresh,
            // 国内版 App 是 workbuddy；这条头错了会被渠道网关拒（网关实测）
            "X-Auth-Refresh-Source" to "workbuddy",
            "X-CodeBuddy-Request" to "1",
            "Accept-Language" to "zh-CN",
            "X-User-Id" to old.uid,
            "X-Domain" to old.domain,
        )
        if (old.enterpriseId.isNotBlank()) headers["X-Enterprise-Id"] = old.enterpriseId
        return try {
            val text = HttpClient.postString(
                url = "$CHAT_ENDPOINT/v2/plugin/auth/token/refresh",
                body = "{}",
                headers = headers,
                connectTimeout = 12_000,
                readTimeout = 20_000,
            )
            val parsed = JSONObject(text)
            // 网关里 inner = parsed.data.data ?? parsed.data（两种包裹都出现过）
            val inner = parsed.optJSONObject("data")?.let { d ->
                d.optJSONObject("data") ?: d
            } ?: parsed
            val access = inner.optString("accessToken").ifBlank {
                throw IllegalStateException("refresh response has no accessToken")
            }
            val nextRefresh = inner.optString("refreshToken").ifBlank { old.refresh }
            val expiresIn = inner.optInt("expiresIn", 0)
            val next = old.copy(
                access = access,
                refresh = nextRefresh,
                expiresAtMs = expiryFromToken(access, expiresIn),
            )
            saveCredential(ctx, next)
            Log.i(TAG, "refresh ok, uid=${old.uid.take(8)}")
            true
        } catch (e: Exception) {
            // 绝不打印响应体全文（可能含 token）；只记类型与简短消息
            Log.w(TAG, "refresh failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            false
        }
    }

    /** 若凭据即将过期则刷新（调用方在发聊天前调用） */
    fun refreshIfNeeded(ctx: Context): Boolean {
        val c = getCredential(ctx) ?: return false
        return if (c.expired) refresh(ctx) else true
    }

    // ═══════════════════ Step 4: 身份头 ═══════════════════

    /**
     * 聊天/目录请求的完整额外 header（除 Authorization 外）。
     * 由 LlmRegistry 注入到 OpenAiService.extraHeaders。
     * 纯函数（只依赖传入的凭据），可在主线程调用。
     */
    fun chatHeaders(c: Credential): Map<String, String> = buildMap {
        put("X-Agent-Purpose", "conversation")
        put("X-CodeBuddy-Request", "1")
        put("Accept-Language", "zh-CN")
        put("X-IDE-Type", "WorkBuddy")
        put("X-IDE-Name", "WorkBuddy")
        put("X-IDE-Version", APP_VERSION)
        put("X-Product-Version", APP_VERSION)
        put("X-Product", "WorkBuddy")
        put("User-Agent", "CLI/$CLI_VERSION CodeBuddy/$CLI_VERSION")
        put("X-Env-ID", "production")
        put("X-Domain", c.domain.ifBlank { "www.codebuddy.cn" })
        put("X-User-Id", c.uid)
        if (c.enterpriseId.isNotBlank()) put("X-Enterprise-Id", c.enterpriseId)
    }

    /** 目录请求（/v3/config）的 UA 与聊天不同：用桌面 App 三段式 UA */
    fun catalogHeaders(c: Credential): Map<String, String> = buildMap {
        putAll(chatHeaders(c))
        put("User-Agent", "WorkBuddy/$APP_VERSION WorkBuddy/$APP_VERSION CLI/$CLI_VERSION")
    }

    // ═══════════════════ Step 5: 模型目录（/v3/config + /v2/.../models）═══════════════════

    /**
     * 拉取 WorkBuddy 完整模型目录（阻塞，IO 线程调用）。
     *
     * ⚠️ 不能用 OpenAI 协议的 `GET /v2/models` —— 那个端点返回的不是 WB 模型目录
     * （实测返回 [deepseek-flash, deepseek-v4-pro]，与真正可用模型无关）。
     * 照搬网关 `CATALOG_PATHS`：两个端点都请求、按 id 合并去重，任一成功即用。
     */
    fun fetchCatalog(): List<String> {
        val c = cached ?: return emptyList()
        val paths = listOf("/v3/config", "/v2/enterprises/personal/models")
        val merged = LinkedHashMap<String, Unit>()
        var ok = false
        for (path in paths) {
            try {
                val text = HttpClient.getString(
                    url = "$CHAT_ENDPOINT$path",
                    headers = catalogHeaders(c),
                    connectTimeout = 12_000,
                    readTimeout = 12_000,
                )
                val ids = parseCatalogIds(text)
                if (ids.isNotEmpty()) {
                    ok = true
                    ids.forEach { merged[it] = Unit }
                }
            } catch (e: Exception) {
                Log.w(TAG, "catalog $path failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            }
        }
        Log.i(TAG, "catalog fetched: ${merged.size} models (ok=$ok)")
        return merged.keys.toList()
    }

    /**
     * 纯函数：从一个目录端点的 JSON 里抽模型 id 列表。
     * 兼容网关见到的三种包裹层级：`data.models` / `data.data.models` / `data.Data.models`，
     * 每项取字符串 `id`。解析不出返回空列表（绝不编）。
     */
    internal fun parseCatalogIds(json: String): List<String> = try {
        val root = JSONObject(json)
        val data = root.optJSONObject("data") ?: root
        val arr = data.optJSONArray("models")
            ?: data.optJSONObject("data")?.optJSONArray("models")
            ?: data.optJSONObject("Data")?.optJSONArray("models")
            ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
        }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * 目录条目：id + 官方显示名 + 倍率。
     * ⚠️ 2026-11-29 上游实测（同账号直调）：**`/v3/config` 的模型项自带 credits**
     * （58 个里 36 个有，如 fast-model "x0.15"、balanced-model "x0.50"、deep-model "x1.00"），
     * 倍率不必依赖会单独 401 的 enterprises 端点；显示名是官方中文名（快速/均衡/极致）。
     */
    data class CatalogEntry(val id: String, val name: String?, val credits: Double?)

    /**
     * 拉取**官方选择器实际展示**的模型（阻塞，IO 线程调用）。
     *
     * ⚠️ 不是全量目录！网关 `officialPickerIds()` 复刻的官方判据（2026-11-29 同账号
     * 直调上游实锤：全量 58 个，官方选择器 = 唯一 agent（name `cli`，default 标签）
     * 的 17 个模型 + chat/custom 标签模型；glm-5.3 已下架换成 glm-5.4）：
     * ① `agents[]` 里带 `default` 标签那组的 models（兜底 name=="cli" → 第一个带 models 的）；
     * ② 模型目录里带 `chat` 标签的；
     * ③ 带 `custom` 标签 / `custom:` 前缀的（用户自定义在官方 GUI 始终可见）。
     * **顺序 = agent 组内顺序在前、chat/custom 按目录顺序追加**（与官方界面一致）。
     * 判据失效（拿不到 picker）时回退全量目录——宁可多列也不空列。
     */
    fun fetchPickerModels(): List<CatalogEntry> {
        val c = cached ?: return emptyList()
        return try {
            val text = HttpClient.getString(
                url = "$CHAT_ENDPOINT/v3/config",
                headers = catalogHeaders(c),
                connectTimeout = 12_000,
                readTimeout = 12_000,
            )
            var entries = parseCatalogEntries(text)
            // P2-10：把当前生效的促销折扣叠加到倍率上（按时区/时段判断，上游缺字段则不变）。
            // 只在 fetch 时算一次，UI 拿到的就是折后倍率；下次目录刷新自动重算，过期活动自然消失。
            val promos = PromotionSchedule.group(
                runCatching { JSONObject(text).opt("modelPromotions") }.getOrNull(),
            )
            if (promos.isNotEmpty()) {
                entries = entries.map { e ->
                    val sel = PromotionSchedule.select(promos[e.id].orEmpty())
                    if (sel.active && sel.discounted && e.credits != null && sel.rule?.factor != null) {
                        e.copy(credits = e.credits * sel.rule.factor!!)
                    } else {
                        e
                    }
                }
            }
            val order = parseOfficialPickerOrder(text)
            val list = if (order.isNullOrEmpty()) entries else {
                val byId = entries.associateBy { it.id }
                order.mapNotNull { byId[it] }.ifEmpty { entries }
            }
            Log.i(TAG, "picker models: ${list.size}/${entries.size} (order=${order?.size ?: -1})")
            list
        } catch (e: Exception) {
            Log.w(TAG, "fetchPickerModels failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            emptyList()
        }
    }

    /** 纯函数：抽模型 id + name + credits（层级兼容 parseCatalogIds 同款三种包裹）。 */
    internal fun parseCatalogEntries(json: String): List<CatalogEntry> = try {
        val root = JSONObject(json)
        val data = root.optJSONObject("data") ?: root
        val arr = data.optJSONArray("models")
            ?: data.optJSONObject("data")?.optJSONArray("models")
            ?: data.optJSONObject("Data")?.optJSONArray("models")
            ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val m = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = m.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CatalogEntry(
                id = id,
                name = m.optString("name").takeIf { it.isNotBlank() },
                credits = creditsOf(m.opt("credits")),
            )
        }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * 纯函数：官方选择器可见模型 id 集合（网关 officialPickerIds 同款判据）。
     * 判据失效返回 null（= 未知，调用方回退全量，不能因此把模型全藏了）。
     */
    internal fun parseOfficialPickerIds(json: String): Set<String>? =
        parseOfficialPickerOrder(json)?.toSet()

    /**
     * 纯函数：官方选择器的**有序**模型 id（网关 officialPickerIds 判据 + 保序）。
     * ① default agent 的 models（兜底 name=="cli" → 第一个带 models 的）按组内顺序在前；
     * ② chat 标签 / ③ custom 标签或 `custom:` 前缀的按目录顺序追加。
     */
    internal fun parseOfficialPickerOrder(json: String): List<String>? = try {
        val root = JSONObject(json)
        val data = root.optJSONObject("data") ?: return null
        val order = LinkedHashSet<String>()
        // ① agents[]：default 标签优先 → name=="cli" → 第一个带 models 的
        val agents = data.optJSONArray("agents")
        if (agents != null) {
            fun hasModels(a: JSONObject) = (a.optJSONArray("models")?.length() ?: 0) > 0
            fun tagsOf(a: JSONObject): List<String> =
                a.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.optString(it) } }.orEmpty()
            var picker: JSONObject? = null
            for (i in 0 until agents.length()) {
                val a = agents.optJSONObject(i) ?: continue
                if (tagsOf(a).contains("default") && hasModels(a)) { picker = a; break }
            }
            if (picker == null) for (i in 0 until agents.length()) {
                val a = agents.optJSONObject(i) ?: continue
                if (a.optString("name") == "cli" && hasModels(a)) { picker = a; break }
            }
            if (picker == null) for (i in 0 until agents.length()) {
                val a = agents.optJSONObject(i) ?: continue
                if (hasModels(a)) { picker = a; break }
            }
            picker?.optJSONArray("models")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { order.add(it) }
                }
            }
        }
        // ②③ 模型目录：chat 标签 + custom（官方 GUI 同款），按目录顺序追加
        val models = data.optJSONArray("models")
        if (models != null) {
            for (i in 0 until models.length()) {
                val m = models.optJSONObject(i) ?: continue
                val id = m.optString("id").takeIf { it.isNotBlank() } ?: continue
                val tags = m.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.optString(it) } }.orEmpty()
                if (tags.contains("chat") || tags.contains("custom") || id.startsWith("custom:")) order.add(id)
            }
        }
        if (order.isEmpty()) null else order.toList()
    } catch (e: Exception) {
        null
    }

    // ═══════════════════ Step 6: 积分余额 ═══════════════════

    /**
     * 兜底拉取各模型的积分消耗倍率（阻塞，IO 线程调用；`/v3/config` 已带大部分
     * 模型的 credits，本方法只补 enterprises 端点独有的条目）。
     *
     * 倍率来自 `/v2/enterprises/personal/models` 每项的 `credits` 字段：上游可能给
     * 数字（0.11）或 `"x0.29 credits"` 字符串，`creditsOf` 都认。
     *
     * ⚠️ 该端点对插件 OAuth token（手机登录就是这种）会**单独 401**——桌面 SSO token
     * 实测 200、插件 token 实测 401（2026-11-29 同账号两种 token 对照）。401 就 401，
     * **不再用过时实测值兜底**（旧表里的 glm-5.3→0.79 已下架，展示出来反而与 WB
     * 界面对不上）。拿不到就不显示，绝不编数。
     */
    fun fetchCredits(): Map<String, Double> {
        val c = cached ?: return emptyMap()
        return try {
            parseCredits(
                HttpClient.getString(
                    url = "$CHAT_ENDPOINT/v2/enterprises/personal/models",
                    headers = catalogHeaders(c),
                    connectTimeout = 12_000,
                    readTimeout = 12_000,
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "fetchCredits failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            emptyMap()
        }
    }

    /** 纯函数：从目录 JSON 抽 id → 倍率。层级兼容 parseCatalogIds 同款三种包裹。 */
    internal fun parseCredits(json: String): Map<String, Double> = try {
        val root = JSONObject(json)
        val data = root.optJSONObject("data") ?: root
        val arr = data.optJSONArray("models")
            ?: data.optJSONObject("data")?.optJSONArray("models")
            ?: data.optJSONObject("Data")?.optJSONArray("models")
            ?: return emptyMap()
        val out = LinkedHashMap<String, Double>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val id = m.optString("id").takeIf { it.isNotBlank() } ?: continue
            creditsOf(m.opt("credits"))?.let { out[id] = it }
        }
        out
    } catch (e: Exception) {
        emptyMap()
    }

    /**
     * 纯函数：倍率字段解析——数字直接用；字符串取 `x0.11` 里的数字（网关 creditsOf 同款）。
     * 其他形态返回 null（不猜）。
     */
    internal fun creditsOf(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> Regex("x\\s*([0-9]*\\.?[0-9]+)", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.get(1)?.toDoubleOrNull()
        else -> null
    }

    /**
     * 查询账号积分余额（阻塞，IO 线程调用）。
     *
     * 照搬网关 `fetchQuota`：个人版 POST /v2/billing/meter/get-user-resource，
     * 从 data.Response.Data.Accounts[] 汇总 CapacityRemain / CycleCapacityRemain。
     * ⚠️ billing 网关按登录域名走：www.workbuddy.cn 账号必须用 www.workbuddy.cn，
     * 发到 codebuddy.cn 会 401。取不到返回 null（绝不编 0）。
     */
    fun queryQuota(): Int? {
        val c = cached ?: return null
        return try {
            val base = billingBase(c.domain)
            val body = quotaBody()
            val text = HttpClient.postString(
                url = "$base/v2/billing/meter/get-user-resource",
                body = body,
                headers = billingHeaders(c),
                connectTimeout = 12_000,
                readTimeout = 15_000,
            )
            parseQuota(text)
        } catch (e: Exception) {
            Log.w(TAG, "queryQuota failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            null
        }
    }

    /** 计费网关 base：跟着登录域名走（网关 billingBase 同款判据） */
    internal fun billingBase(domain: String): String = when {
        domain.contains("codebuddy.ai", ignoreCase = true) -> "https://www.codebuddy.ai"
        domain.contains("workbuddy.ai", ignoreCase = true) -> "https://www.workbuddy.ai"
        domain.contains("workbuddy.cn", ignoreCase = true) -> "https://www.workbuddy.cn"
        else -> "https://www.codebuddy.cn"
    }

    private fun billingHeaders(c: Credential): Map<String, String> = buildMap {
        put("Authorization", "Bearer ${c.access}")
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("X-User-Id", c.uid)
        if (c.enterpriseId.isNotBlank()) put("X-Enterprise-Id", c.enterpriseId)
    }

    /**
     * 纯函数：解析积分响应，返回总剩余积分；读不到返回 null。
     * 包裹层级：`data.Response.Data.Accounts[]`（也兼容 `data.Accounts[]`）。
     * CapacityType==4 是月卡，用 CycleCapacityRemain；否则 CapacityRemain。负数归 0。
     * ★ 只要上游返回了**非空账号清单**就给出余额（2026-12-05）：积分用完时所有
     * remain 都是 0，原先 `remain > 0` 才计入的写法会让 found 永远为 false → 返回
     * null → UI 显示 "--"，把「余额 0」误报成「查不到」。null 只留给清单缺失/为空
     * （真·查不到）的情况。
     */
    internal fun parseQuota(json: String): Int? {
        return try {
            val root = JSONObject(json)
            if (root.optInt("code", -1) != 0) return null
            val data = root.optJSONObject("data") ?: return null
            val resp = data.optJSONObject("Response")?.optJSONObject("Data") ?: data
            val accounts = resp.optJSONArray("Accounts") ?: return null
            if (accounts.length() == 0) return null
            var total = 0.0
            for (i in 0 until accounts.length()) {
                val a = accounts.optJSONObject(i) ?: continue
                val monthly = a.optInt("CapacityType", 0) == 4
                val remain = if (monthly) a.optDouble("CycleCapacityRemain", 0.0)
                else a.optDouble("CapacityRemain", 0.0)
                total += maxOf(remain, 0.0)
            }
            total.toInt()
        } catch (e: Exception) {
            null
        }
    }

    // ═══════════════════ 纯函数工具（便于单测）═══════════════════

    private fun loginHeaders(token: String? = null): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("Accept", "application/json, text/plain, */*")
        put("X-Requested-With", "XMLHttpRequest")
        put("Origin", LOGIN_ORIGIN)
        put("Referer", "$LOGIN_ORIGIN/")
        put("User-Agent", LOGIN_UA)
        if (!token.isNullOrBlank()) put("Authorization", "Bearer $token")
    }

    /** 用 expiresIn 或 JWT exp 兜底算过期时间（网关 expiryFromToken 同款） */
    internal fun expiryFromToken(access: String, expiresIn: Int): Long {
        if (expiresIn > 0) return System.currentTimeMillis() + expiresIn * 1000L
        val exp = jwtExp(access)
        if (exp > 0) return exp * 1000L
        return System.currentTimeMillis() + 3600_000L
    }

    /** 解析 JWT 的 exp 声明（不校验签名，只取过期时间）；解析失败返回 0 */
    internal fun jwtExp(token: String): Long {
        val parts = token.split(".")
        if (parts.size < 2) return 0
        // java.util.Base64 在 JVM 单测与 Android 上行为一致（android.util.Base64 单测里会抛 "not mocked"）
        return try {
            val payload = String(
                java.util.Base64.getUrlDecoder().decode(parts[1]),
                Charsets.UTF_8,
            )
            (JSONObject(payload).optLong("exp")).let { if (it > 0) it else 0 }
        } catch (e: Exception) {
            0
        }
    }

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private fun randomUuid(): String = java.util.UUID.randomUUID().toString()
}
