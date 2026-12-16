package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject

/**
 * C2（2026-11-24）：`ctx.theme` 宿主后端测试。
 *
 * 判据（官方 ui-theme 契约逐条）：
 * - setTheme 未注册 id 抛错（返回错误文案）、同 id no-op；
 * - register 重复 id 抛错、`system` 不可注册；
 * - overrideTokens 必须 {light,dark} 双值（裸字符串拒绝）、同 source 整层替换、
 *   disposer 只删自己那层；
 * - 句柄：全局唯一、disposer 幂等、owner 批量回收；
 * - 每个用例用独立 Registry（不污染 Default 单例）。
 */
class DshThemeBridgeTest {

    private lateinit var reg: DshThemeTokens.Registry

    @Before
    fun setUp() {
        reg = DshThemeTokens.Registry(systemDark = true)
        DshThemeBridge.clearAllForTest()
    }

    private fun defJson(id: String, scheme: String = "dark", token: String = "#111") =
        """{"id":"$id","colorScheme":"$scheme","tokens":{"--dsw-alias-bg-base":"$token"}}"""

    // ── getTheme ────────────────────────────────────────────

    @Test
    fun `getThemeJson carries preference themes and tokens`() {
        val o = JSONObject(DshThemeBridge.getThemeJson(reg))
        assertEquals("system", o.getString("preference"))
        assertEquals(true, o.getJSONArray("themes").toList().contains("light"))
        assertTrue(o.has("revision"))
        // 内置 light/dark 无 token ⇒ 空对象（不是缺字段）
        assertNotNull(o.getJSONObject("tokens"))
    }

    @Test
    fun `getThemeJson reflects registered theme tokens`() {
        DshThemeBridge.register("p", defJson("eva", token = "#0a0a0a"), reg)
        DshThemeBridge.setTheme("eva", reg)
        val o = JSONObject(DshThemeBridge.getThemeJson(reg))
        assertEquals("eva", o.getString("preference"))
        assertEquals("eva", o.getString("themeId"))
        assertEquals("#0a0a0a", o.getJSONObject("tokens").getString("--dsw-alias-bg-base"))
    }

    // ── setTheme ────────────────────────────────────────────

    @Test
    fun `setTheme rejects unknown id with message`() {
        val err = DshThemeBridge.setTheme("nope", reg)
        assertNotNull("未注册 id 必须返回错误文案（JS 侧据此 throw）", err)
        assertTrue(err!!.contains("not registered"))
    }

    @Test
    fun `setTheme accepts system and registered ids`() {
        assertNull(DshThemeBridge.setTheme("light", reg))
        assertNull(DshThemeBridge.setTheme("system", reg))
        DshThemeBridge.register("p", defJson("eva"), reg)
        assertNull(DshThemeBridge.setTheme("eva", reg))
    }

    // ── register ────────────────────────────────────────────

    @Test
    fun `register returns unique handles and disposes cleanly`() {
        val a = DshThemeBridge.register("p", defJson("t1"), reg).getOrThrow()
        val b = DshThemeBridge.register("p", defJson("t2"), reg).getOrThrow()
        assertTrue(a != b)
        assertEquals(2, DshThemeBridge.pendingCount())
        assertTrue(DshThemeBridge.dispose(a))
        assertEquals(1, DshThemeBridge.pendingCount())
        // 幂等：再 dispose 同句柄返回 false，不抛
        assertEquals(false, DshThemeBridge.dispose(a))
    }

    @Test
    fun `register rejects duplicate id and system`() {
        DshThemeBridge.register("p", defJson("dup"), reg).getOrThrow()
        val dup = DshThemeBridge.register("p2", defJson("dup"), reg)
        assertTrue(dup.isFailure)
        assertTrue(dup.exceptionOrNull()!!.message!!.contains("already registered"))
        val sys = DshThemeBridge.register("p", defJson("system"), reg)
        assertTrue(sys.isFailure)
        assertTrue(sys.exceptionOrNull()!!.message!!.contains("preference"))
    }

    @Test
    fun `register same owner re-register replaces previous registration`() {
        // 2026-12-16：WebView 重建/换肤时旧页面没跑 JS cleanup，同 owner 重注册同 id
        // 不应抛 already registered（否则 dsh-theme-eva 自愈死循环刷屏）。
        val first = DshThemeBridge.register("p", defJson("eva-02", token = "#111"), reg).getOrThrow()
        val second = DshThemeBridge.register("p", defJson("eva-02", token = "#222"), reg).getOrThrow()
        assertTrue(first != second)
        assertEquals(1, DshThemeBridge.pendingCount())
        DshThemeBridge.setTheme("eva-02", reg)
        val tokens = JSONObject(DshThemeBridge.getThemeJson(reg)).getJSONObject("tokens")
        assertEquals("#222", tokens.getString("--dsw-alias-bg-base"))
        // 旧句柄已回收：dispose 返回 false，不误拆新注册
        assertEquals(false, DshThemeBridge.dispose(first))
        assertEquals(1, DshThemeBridge.pendingCount())
    }

    @Test
    fun `register rejects malformed definition`() {
        // 缺 id
        assertTrue(DshThemeBridge.register("p", """{"colorScheme":"dark"}""", reg).isFailure)
        // colorScheme 非法
        assertTrue(DshThemeBridge.register("p", """{"id":"x","colorScheme":"blue"}""", reg).isFailure)
        // 坏 JSON
        assertTrue(DshThemeBridge.register("p", "not json", reg).isFailure)
    }

    // ── overrideTokens ──────────────────────────────────────

    @Test
    fun `override requires both modes`() {
        val ok = DshThemeBridge.override(
            "p", "eva-pkg",
            """{"--dsw-alias-bg-base":{"light":"#fff","dark":"#000"}}""",
            reg,
        )
        assertTrue(ok.isSuccess)
        val bare = DshThemeBridge.override(
            "p", "eva-pkg",
            """{"--dsw-alias-bg-base":"#000"}""",
            reg,
        )
        assertTrue("裸字符串覆盖必须被拒（官方 teaching error）", bare.isFailure)
    }

    @Test
    fun `override layers compose and disposer removes only its own layer`() {
        DshThemeBridge.setTheme("dark", reg)
        val first = DshThemeBridge.override(
            "p", "a",
            """{"--dsw-alias-bg-base":{"light":"#111","dark":"#111"}}""",
            reg,
        ).getOrThrow()
        assertEquals("#111", JSONObject(DshThemeBridge.getThemeJson(reg)).getJSONObject("tokens").getString("--dsw-alias-bg-base"))
        // 同 source 重设 = 整层替换，旧句柄 dispose 变 no-op（不拆新层）
        val second = DshThemeBridge.override(
            "p", "a",
            """{"--dsw-alias-bg-base":{"light":"#222","dark":"#222"}}""",
            reg,
        ).getOrThrow()
        assertEquals("#222", JSONObject(DshThemeBridge.getThemeJson(reg)).getJSONObject("tokens").getString("--dsw-alias-bg-base"))
        DshThemeBridge.dispose(first)
        assertEquals("旧层 disposer 是 no-op，新层仍在", "#222", JSONObject(DshThemeBridge.getThemeJson(reg)).getJSONObject("tokens").getString("--dsw-alias-bg-base"))
        DshThemeBridge.dispose(second)
        assertTrue("新层撤掉后覆盖消失", !JSONObject(DshThemeBridge.getThemeJson(reg)).getJSONObject("tokens").has("--dsw-alias-bg-base"))
    }

    // ── owner 批量回收 ──────────────────────────────────────

    @Test
    fun `disposeOwner reclaims only that plugin's handles`() {
        DshThemeBridge.register("alice", defJson("a1"), reg).getOrThrow()
        DshThemeBridge.register("bob", defJson("b1"), reg).getOrThrow()
        assertEquals(1, DshThemeBridge.disposeOwner("alice"))
        assertEquals(1, DshThemeBridge.pendingCount())
        assertEquals(0, DshThemeBridge.disposeOwner("alice")) // 幂等
        // bob 的主题还注册着（dispose alice 不误伤）
        assertNull(DshThemeBridge.setTheme("b1", reg))
    }

    // ── inspect ─────────────────────────────────────────────

    @Test
    fun `inspectJson lists builtin and dynamic tokens sorted`() {
        // 注册一个**新名字**的 token（内置 14 条之外），才能证明动态 token 会被收进目录
        DshThemeBridge.register(
            "p",
            """{"id":"eva","colorScheme":"dark","tokens":{"--lab-custom-token":"#123"}}""",
            reg,
        ).getOrThrow()
        val arr = org.json.JSONArray(DshThemeBridge.inspectJson(reg))
        assertEquals("内置 14 条 + 动态 1 条", 15, arr.length())
        val names = (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }
        assertEquals(names.sorted(), names)
        assertTrue(names.contains("--lab-custom-token"))
    }
}
