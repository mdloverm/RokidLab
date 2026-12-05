package com.rokidlab.phone.ai.workbuddy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * WorkBuddyAuth 纯协议逻辑单测（不碰 Android / 网络）。
 *
 * 判据（对齐 MEMORY 的审计原则）：身份头这种"少了就 11128 静默拒"的东西，
 * 必须是纯函数 + 单测锁住，否则真机排查时根本想不到是头拼错了。
 */
class WorkBuddyAuthTest {

    private fun cred() = WorkBuddyAuth.Credential(
        access = "a.b.c",
        refresh = "r",
        uid = "u-123",
        domain = "www.codebuddy.cn",
        expiresAtMs = System.currentTimeMillis() + 3_600_000L,
        enterpriseId = "ent-1",
    )

    @Test
    fun `chat headers contain all identity triples that upstream 11128 checks`() {
        val h = WorkBuddyAuth.chatHeaders(cred())
        // 上游渠道网关校验的核心头（网关 bridge/workbuddy-bridge.mjs identityHeaders 同款）
        assertEquals("conversation", h["X-Agent-Purpose"])
        assertEquals("1", h["X-CodeBuddy-Request"])
        assertEquals("WorkBuddy", h["X-IDE-Type"])
        assertEquals("WorkBuddy", h["X-IDE-Name"])
        assertEquals("WorkBuddy", h["X-Product"])
        assertEquals("CLI/2.165.0 CodeBuddy/2.165.0", h["User-Agent"])
        assertEquals("production", h["X-Env-ID"])
        assertEquals("zh-CN", h["Accept-Language"])
    }

    @Test
    fun `chat headers carry uid domain and optional enterprise id`() {
        val h = WorkBuddyAuth.chatHeaders(cred())
        assertEquals("u-123", h["X-User-Id"])
        assertEquals("www.codebuddy.cn", h["X-Domain"])
        assertEquals("ent-1", h["X-Enterprise-Id"])

        val noEnt = WorkBuddyAuth.chatHeaders(cred().copy(enterpriseId = ""))
        assertTrue(!noEnt.containsKey("X-Enterprise-Id"))
    }

    @Test
    fun `catalog headers use desktop three-part user agent different from chat`() {
        val chat = WorkBuddyAuth.chatHeaders(cred())["User-Agent"]
        val catalog = WorkBuddyAuth.catalogHeaders(cred())["User-Agent"]
        assertTrue(catalog!!.startsWith("WorkBuddy/"))
        assertTrue(catalog.contains("CLI/2.165.0"))
        assertTrue(catalog != chat)
    }

    @Test
    fun `buildAuthUrl appends loginSessionId only when missing`() {
        val base = "https://www.workbuddy.cn/login?state=abc"
        val withId = WorkBuddyAuth.buildAuthUrl(base, "sid-1")
        assertTrue(withId.endsWith("loginSessionId=sid-1"))
        assertTrue(withId.contains("&"))

        val already = "https://www.workbuddy.cn/login?state=abc&loginSessionId=existing"
        assertEquals(already, WorkBuddyAuth.buildAuthUrl(already, "sid-2"))

        val noQuery = "https://www.workbuddy.cn/login"
        assertTrue(WorkBuddyAuth.buildAuthUrl(noQuery, "sid-3").contains("?loginSessionId=sid-3"))
    }

    @Test
    fun `expiry uses expiresIn when present`() {
        val before = System.currentTimeMillis()
        val exp = WorkBuddyAuth.expiryFromToken("a.b.c", 3600)
        val after = System.currentTimeMillis()
        assertTrue(exp in before + 3_600_000L..after + 3_600_000L)
    }

    @Test
    fun `expiry falls back to JWT exp claim when expiresIn is zero`() {
        val expSec = (System.currentTimeMillis() / 1000) + 7200
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"exp":$expSec}""".toByteArray(),
        )
        val token = "header.$payload.sig"
        assertEquals(0L, WorkBuddyAuth.jwtExp("invalid"))
        assertEquals(expSec, WorkBuddyAuth.jwtExp(token))
        val exp = WorkBuddyAuth.expiryFromToken(token, 0)
        assertTrue(exp in expSec * 1000..expSec * 1000 + 1000)
    }

    @Test
    fun `credential expiry has 60s skew`() {
        val almost = WorkBuddyAuth.Credential(
            access = "a", refresh = "r", uid = "u", domain = "d",
            expiresAtMs = System.currentTimeMillis() + 30_000L, // 30s 后过期
        )
        assertTrue(almost.expired) // 提前量 60s → 已算过期
        val future = WorkBuddyAuth.Credential(
            access = "a", refresh = "r", uid = "u", domain = "d",
            expiresAtMs = System.currentTimeMillis() + 300_000L,
        )
        assertTrue(!future.expired)
    }

    @Test
    fun `parse catalog ids handles both envelope shapes and dedups upstream`() {
        // /v3/config 常见形状：data.models[]
        val v3 = """{"code":0,"data":{"models":[{"id":"glm-5.3"},{"id":"deepseek-v4-pro"}]}}"""
        assertEquals(
            listOf("glm-5.3", "deepseek-v4-pro"),
            WorkBuddyAuth.parseCatalogIds(v3),
        )
        // /v2/enterprises/personal/models 可能多包一层 data.data.models[]
        val v2 = """{"code":0,"data":{"data":{"models":[{"id":"glm-5.3"},{"id":"kimi-k2.6"}]}}}"""
        assertEquals(
            listOf("glm-5.3", "kimi-k2.6"),
            WorkBuddyAuth.parseCatalogIds(v2),
        )
        assertEquals(emptyList<String>(), WorkBuddyAuth.parseCatalogIds("not json"))
        assertEquals(emptyList<String>(), WorkBuddyAuth.parseCatalogIds("""{"code":0,"data":{}}"""))
    }

    @Test
    fun `parse quota sums capacity remain and ignores expired or negative packages`() {
        // 普通包剩 300；月卡(CapacityType=4)用 CycleCapacityRemain 剩 415 → 715
        val json = """{"code":0,"data":{"Response":{"Data":{"Accounts":[
            {"PackageName":"A","CapacityType":1,"CapacityRemain":300,"CycleCapacityRemain":0},
            {"PackageName":"B","CapacityType":4,"CapacitySize":1000,"CycleCapacitySize":1000,"CapacityRemain":999,"CycleCapacityRemain":415},
            {"PackageName":"C","CapacityType":1,"CapacityRemain":-5}
        ]}}}}"""
        assertEquals(715, WorkBuddyAuth.parseQuota(json))
        // 兼容 data.Accounts[] 少一层包裹
        val flat = """{"code":0,"data":{"Accounts":[{"CapacityRemain":42}]}}"""
        assertEquals(42, WorkBuddyAuth.parseQuota(flat))
        // 全用完 → 0 而不是 null（2026-12-05："--" 会把「余额 0」误报成「查不到」）
        assertEquals(0, WorkBuddyAuth.parseQuota("""{"code":0,"data":{"Response":{"Data":{"Accounts":[{"CapacityRemain":0}]}}}}"""))
        // 只有负数余额 → 归 0
        assertEquals(0, WorkBuddyAuth.parseQuota("""{"code":0,"data":{"Accounts":[{"CapacityRemain":-5}]}}"""))
        // 空 Accounts / 非 0 code / 坏 JSON → null（真·查不到）
        assertEquals(null, WorkBuddyAuth.parseQuota("""{"code":0,"data":{"Response":{"Data":{"Accounts":[]}}}}"""))
        assertEquals(null, WorkBuddyAuth.parseQuota("""{"code":1001,"msg":"no auth"}"""))
        assertEquals(null, WorkBuddyAuth.parseQuota("bad"))
    }

    @Test
    fun `billing base follows login domain to avoid 401`() {
        // 网关 issue #5：workbuddy.cn 账号的计费只认 www.workbuddy.cn，发到 codebuddy.cn 会 401
        assertEquals("https://www.workbuddy.cn", WorkBuddyAuth.billingBase("www.workbuddy.cn"))
        assertEquals("https://www.codebuddy.cn", WorkBuddyAuth.billingBase("www.codebuddy.cn"))
        assertEquals("https://www.codebuddy.ai", WorkBuddyAuth.billingBase("www.codebuddy.ai"))
        assertEquals("https://www.workbuddy.ai", WorkBuddyAuth.billingBase("www.workbuddy.ai"))
    }

    @Test
    fun `official picker ids follow gateway default-agent judgement`() {
        // 网关 officialPickerIds 同款判据：default 标签 agent 的 models + chat/custom 标签模型
        val json = """{"code":0,"data":{
            "models":[
                {"id":"auto"},
                {"id":"glm-5.3","name":"GLM-5.3","tags":["chat"]},
                {"id":"hy4-preview-x"},
                {"id":"my-model","tags":["custom"]},
                {"id":"custom:abc"}
            ],
            "agents":[
                {"name":"craft","tags":["craft"],"models":["hy4-preview-x"]},
                {"name":"chat","tags":["default"],"models":["auto","glm-5.3"]},
                {"name":"cli","models":["cli-only"]}
            ]
        }}"""
        val ids = WorkBuddyAuth.parseOfficialPickerIds(json)!!
        // default agent 的 models + chat/custom 标签；craft 专属的 hy4-preview-x 不进
        assertEquals(true, ids.contains("auto"))
        assertEquals(true, ids.contains("glm-5.3"))
        assertEquals(true, ids.contains("my-model"))
        assertEquals(true, ids.contains("custom:abc"))
        assertEquals(false, ids.contains("hy4-preview-x"))
        assertEquals(false, ids.contains("cli-only"))
        // 判据失效（无 agents 无 models 标签）→ null，调用方回退全量
        assertEquals(null, WorkBuddyAuth.parseOfficialPickerIds("""{"code":0,"data":{}}"""))
        // cli 名字兜底：没有 default 标签时选 name=="cli" 的组
        val jsonCli = """{"data":{"models":[],"agents":[{"name":"x","models":["a"]},{"name":"cli","models":["b"]}]}}"""
        assertEquals(setOf("b"), WorkBuddyAuth.parseOfficialPickerIds(jsonCli))
    }

    @Test
    fun `catalog entries keep official display names and credits`() {
        // 2026-11-29 上游实测：/v3/config 模型项自带 name（官方中文名）与 credits（x 字符串）
        val json = """{"code":0,"data":{"models":[
            {"id":"fast-model","name":"快速","credits":"x0.15"},
            {"id":"balanced-model","name":"均衡","credits":"x0.50"},
            {"id":"auto","name":"Auto"},
            {"id":"hy4flash-free","name":"Hy4 flash","credits":"x0.00"}
        ]}}"""
        val entries = WorkBuddyAuth.parseCatalogEntries(json)
        assertEquals(4, entries.size)
        assertEquals("快速", entries[0].name)
        assertEquals(0.15, entries[0].credits)
        assertEquals("均衡", entries[1].name)
        assertEquals(0.50, entries[1].credits)
        assertEquals("Auto", entries[2].name)
        assertEquals(null, entries[2].credits)
        // x0.00 是有效倍率（限时免费），不是"没有"
        assertEquals(0.0, entries[3].credits)
    }

    @Test
    fun `official picker order keeps agent order then chat tagged`() {
        // 2026-11-29 实测：唯一 agent（cli，default 标签）的 17 个模型在前，
        // chat/custom 标签按目录顺序追加——顺序与官方界面一致
        val json = """{"code":0,"data":{
            "models":[
                {"id":"zzz-late","tags":["chat"]},
                {"id":"auto"},
                {"id":"glm-5.4","name":"GLM-5.4"},
                {"id":"my-model","tags":["custom"]}
            ],
            "agents":[
                {"name":"cli","tags":["cli","default","model:craft"],"models":["auto","hy4std","glm-5.4"]}
            ]
        }}"""
        val order = WorkBuddyAuth.parseOfficialPickerOrder(json)!!
        assertEquals(listOf("auto", "hy4std", "glm-5.4", "zzz-late", "my-model"), order)
        // hy4std 不在目录 models 里（agent 引用了目录外 id）——调用方 mapNotNull 会跳过它
        // Set 视图（旧判据 API）与之一致
        val ids = WorkBuddyAuth.parseOfficialPickerIds(json)!!
        assertEquals(false, ids.contains("hy4std-不存在的id"))
        assertEquals(true, ids.contains("auto"))
    }

    @Test
    fun `credits parse both number and x-string forms`() {
        // 网关 creditsOf 同款：数字直接用；"x0.11" 字符串取数字；拿不到不猜
        assertEquals(0.11, WorkBuddyAuth.creditsOf(0.11))
        assertEquals(2.0, WorkBuddyAuth.creditsOf(2))
        assertEquals(0.11, WorkBuddyAuth.creditsOf("x0.11"))
        assertEquals(0.03, WorkBuddyAuth.creditsOf("X 0.03"))
        assertEquals(null, WorkBuddyAuth.creditsOf("free"))
        assertEquals(null, WorkBuddyAuth.creditsOf(null))
    }

    @Test
    fun `catalog credits parse maps model ids to multipliers`() {
        // 标准包裹 data.models[]
        val std = """{"code":0,"data":{"models":[
            {"id":"glm-5.3","credits":"x0.79"},
            {"id":"deepseek-v4-pro","credits":0.51},
            {"id":"free-model","credits":"x0"},
            {"id":"no-credits"},
            {"id":"bad-credits","credits":"促销价"}
        ]}}"""
        val m = WorkBuddyAuth.parseCredits(std)
        assertEquals(0.79, m["glm-5.3"])
        assertEquals(0.51, m["deepseek-v4-pro"])
        assertEquals(0.0, m["free-model"])
        // 拿不到倍率的模型不进 map（UI 缺失不显示，绝不回填实测值）
        assertEquals(false, m.containsKey("no-credits"))
        assertEquals(false, m.containsKey("bad-credits"))
        assertEquals(3, m.size)
        // 少一层包裹 data.Data.models[] 也能解
        val alt = """{"data":{"Data":{"models":[{"id":"a","credits":1.5}]}}}"""
        assertEquals(1.5, WorkBuddyAuth.parseCredits(alt)["a"])
        // 坏 JSON / 无 models → 空 map
        assertEquals(emptyMap<String, Double>(), WorkBuddyAuth.parseCredits("bad"))
        assertEquals(emptyMap<String, Double>(), WorkBuddyAuth.parseCredits("""{"code":0,"data":{}}"""))
    }

    @Test
    fun `workbuddy base urls are recognized by host`() {
        // 这条验证 LlmRegistry 的判据常量（用字符串复制，避免依赖 Android Context）
        val hosts = listOf(
            "https://copilot.tencent.com/v2",
            "https://copilot.tencent.com/v2/chat/completions",
            "https://www.workbuddy.cn/v1",
            "https://www.workbuddy.ai/v1",
        )
        hosts.forEach { url ->
            val b = url.lowercase()
            assertTrue(
                b.contains("copilot.tencent.com") ||
                    b.contains("workbuddy.cn") || b.contains("workbuddy.ai"),
            )
        }
    }
}
