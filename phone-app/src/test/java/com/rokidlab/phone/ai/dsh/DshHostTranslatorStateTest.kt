package com.rokidlab.phone.ai.dsh

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宿主翻译器 `/state` 快照解析单测（P2 产品化第 1 步，2026-12-16）。
 *
 * 夹具 `/dsh_translator/snapshot-image-gen.json` 是**实跑** `dsh-tool-image-gen@0.1.0`
 * （`scripts/dsh_host_spike/run_spike.mjs`）后 `host.snapshot()` 的原样输出，只把开发机绝对路径
 * 换成了 guest 工作副本形态——所以这些断言验的是「翻译器真给得出什么」，不是手写的样例。
 */
class DshHostTranslatorStateTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/dsh_translator/$name")) {
            "缺少测试夹具 /dsh_translator/$name"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun `真实 image-gen 快照解析成结构化视图`() {
        val snap = DshHostTranslatorState.parse(fixture("snapshot-image-gen.json"))
        assertNotNull(snap)
        snap!!
        assertTrue(snap.ok)
        assertEquals("dsh-tool-image-gen", snap.pluginName)
        assertEquals("0.1.0", snap.pluginVersion)

        assertEquals(1, snap.rows.size)
        val row = snap.rows[0]
        assertEquals("image-gen", row.id)
        assertEquals("image-gen", row.pluginName)
        assertEquals(DshHostTranslatorState.STATUS_APPLIED, row.status)
        assertNull("error 是 JSON null → 必须是 null 而不是 \"null\" 字符串", row.error)
        assertEquals(listOf("tools", "attachments"), row.inject)
        assertTrue(row.missingInject.isEmpty())
        assertEquals(listOf("image_gen", "image_upload"), row.tools)
        assertTrue(row.sections.isEmpty())

        assertEquals(2, snap.tools.size)
        val gen = snap.tools.first { it.name == "image_gen" }
        assertEquals("image-gen", gen.plugin)
        // parametersJson 必须是可再解析的 JSON Schema：5 个属性 + required=[prompt]
        val schema = JSONObject(gen.parametersJson)
        assertEquals(5, schema.getJSONObject("properties").length())
        assertEquals("prompt", schema.getJSONArray("required").getString(0))

        assertEquals(mapOf("tools.register" to 2), snap.servicesUsed)
        assertEquals(3, snap.logs.size)
        assertEquals("info", snap.logs[0].level)
        assertEquals("image-gen", snap.logs[0].plugin)

        assertTrue("applied 行注册了工具 → usable", snap.usable)
        assertTrue(snap.blockers.isEmpty())
        assertEquals("rows=1 applied=1 tools=2 sections=0 services=1", snap.summary)
    }

    @Test
    fun `缺依赖与抛错的行都进 blockers 且不贡献产出`() {
        val json = """
            {
              "ok": true,
              "plugin": {"name": "dsh-tool-deny", "version": "0.1.2"},
              "rows": [
                {"id": "deny", "name": "dsh-tool-deny", "pluginName": "deny", "status": "applied",
                 "error": null, "inject": ["tools"], "missingInject": [], "tools": [], "sections": ["tools"]},
                {"id": "jobs", "name": "dsh-tool-jobs", "pluginName": "jobs",
                 "status": "skipped-missing-inject", "error": null,
                 "inject": ["jobs"], "missingInject": ["jobs"], "tools": [], "sections": []},
                {"id": "broken", "name": "dsh-broken", "pluginName": "broken", "status": "failed",
                 "error": "apply: TypeError: x is not a function",
                 "inject": ["tools"], "missingInject": [], "tools": [], "sections": []}
              ],
              "tools": [],
              "sections": [{"name": "tools", "order": 500, "plugin": "deny", "text": ""}],
              "promptText": "",
              "servicesUsed": {"tools.restrict": 1},
              "logs": []
            }
        """.trimIndent()
        val snap = DshHostTranslatorState.parse(json)!!
        assertEquals(1, snap.appliedRows.size)
        assertEquals(2, snap.blockers.size)
        val skipped = snap.blockers.first { it.id == "jobs" }
        assertEquals(DshHostTranslatorState.STATUS_SKIPPED_MISSING_INJECT, skipped.status)
        assertEquals(listOf("jobs"), skipped.missingInject)
        val failed = snap.blockers.first { it.id == "broken" }
        assertEquals(DshHostTranslatorState.STATUS_FAILED, failed.status)
        assertEquals("apply: TypeError: x is not a function", failed.error)

        // 1 个 section 被 applied 行注册 → usable
        assertEquals(1, snap.sections.size)
        assertEquals("tools", snap.sections[0].name)
        assertEquals(500.0, snap.sections[0].order, 0.0)
        assertEquals("", snap.sections[0].text)
        assertTrue(snap.usable)
        assertEquals("rows=3 applied=1 tools=0 sections=1 services=1", snap.summary)
    }

    @Test
    fun `没有 applied 行时 usable 为 false（哪怕 rows 不为空）`() {
        val json = """
            {"ok": true, "plugin": null, "rows": [
              {"id": "a", "name": "x", "pluginName": "x", "status": "failed", "error": "boom",
               "inject": [], "missingInject": [], "tools": [], "sections": []}
            ], "tools": [], "sections": [], "promptText": "", "servicesUsed": {}, "logs": []}
        """.trimIndent()
        val snap = DshHostTranslatorState.parse(json)!!
        assertNull(snap.pluginName)
        assertNull(snap.pluginVersion)
        assertEquals(0, snap.appliedRows.size)
        assertEquals(1, snap.blockers.size)
        assertFalse(snap.usable)
    }

    @Test
    fun `非法 JSON 解析失败返回 null 而不是抛异常或假快照`() {
        assertNull(DshHostTranslatorState.parse(""))
        assertNull(DshHostTranslatorState.parse("not json"))
        assertNull(DshHostTranslatorState.parse("[1,2,3]"))
        assertNull(DshHostTranslatorState.parse("{\"ok\":true}")?.takeIf { it.rows.isNotEmpty() || it.tools.isNotEmpty() })
        // 缺字段的合法 JSON：ok=true 但 rows/tools 为空 → 结构存在但无产出
        val bare = DshHostTranslatorState.parse("{\"ok\":true}")
        assertNotNull(bare)
        assertFalse(bare!!.usable)
        assertTrue(bare.rows.isEmpty())
        assertTrue(bare.servicesUsed.isEmpty())
    }
}
