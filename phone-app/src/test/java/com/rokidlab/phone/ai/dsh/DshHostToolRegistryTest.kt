package com.rokidlab.phone.ai.dsh

import android.content.Context
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolContentTrust
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.ToolSchemaValidator
import com.rokidlab.phone.ai.tools.ToolEntry
import com.rokidlab.phone.ai.tools.ToolProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DSH 宿主插件工具接入 `ToolRegistry` 的单测（P2 第 2 步 A，2026-12-17）。
 *
 * 夹具仍是实跑 `dsh-tool-image-gen@0.1.0` 的 `/state` 快照（`snapshot-image-gen.json`）——
 * 验的是「翻译器真给的快照能建成什么样的工具」，不是手写样例。
 * 覆盖：条目构建 / schema 准入 / applied 行过滤 / 提示词段过滤与排序 /
 * 命名与截断 / 结果格式化 / 动态 provider 按来源合并（MCP 与 DSH 互不覆盖）。
 */
class DshHostToolRegistryTest {

    private fun fixtureJson(): JSONObject {
        val text = checkNotNull(javaClass.getResourceAsStream("/dsh_translator/snapshot-image-gen.json")) {
            "缺少测试夹具 /dsh_translator/snapshot-image-gen.json"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        return JSONObject(text)
    }

    private fun snapshotOf(mutate: (JSONObject) -> Unit): DshHostTranslatorState.Snapshot {
        val o = fixtureJson()
        mutate(o)
        return checkNotNull(DshHostTranslatorState.parse(o.toString())) { "测试夹具被改坏，解析失败" }
    }

    // ═══════════ 从真实快照构建工具条目 ═══════════

    @Test
    fun `image-gen 快照建成两个带前缀的工具条目且字段保守`() {
        val snap = checkNotNull(DshHostTranslatorState.parse(fixtureJson().toString()))
        val built = DshHostToolRegistry.build("dsh-tool-image-gen", snap)

        assertEquals(setOf(
            "dsh__dsh-tool-image-gen__image_gen",
            "dsh__dsh-tool-image-gen__image_upload",
        ), built.entries.map { it.name }.toSet())
        assertTrue("合法工具不应被拒", built.rejected.isEmpty())
        assertNull("夹具无提示词段", built.promptText)

        val gen = built.entries.first { it.name.endsWith("__image_gen") }
        assertEquals(ToolRegistry.DOMAIN_DSH, gen.group)
        assertEquals(ToolRegistry.ToolCategory.DSH, gen.category)
        assertEquals("dsh-tool-image-gen · image_gen", gen.dynamicName)
        assertEquals(snap.tools.first { it.name == "image_gen" }.description, gen.dynamicDescription)
        assertEquals("第三方插件工具必须是最保守风险档（确认 + 问不到就拒）",
            ToolRisk.EXTERNAL_SIDE_EFFECT, gen.risk)
        assertTrue("副作用口径 = 失败不重试", gen.sideEffect)
        assertEquals("插件作者内容不当指令", ToolContentTrust.UNTRUSTED_EXTERNAL, gen.contentTrust)
        assertFalse("DSH 工具走本机 proot，不依赖眼镜", gen.requiresGlasses)
        assertEquals("dsh__dsh-tool-image-gen__image_gen", gen.schema.getJSONObject("function").getString("name"))
        assertEquals(DshHostToolRegistry.Binding("dsh-tool-image-gen", "image_gen"),
            built.bindings.getValue("dsh__dsh-tool-image-gen__image_gen"))

        // schema 必须能过本地严格校验（服务端整请求级校验，坏一个所有工具失效）
        built.entries.forEach { e ->
            assertEquals("schema 应通过严格校验: ${e.name}", emptyList<String>(),
                ToolSchemaValidator.validate(e.schema, e.name))
        }
        val params = gen.schema.getJSONObject("function").getJSONObject("parameters")
        assertEquals("object", params.getString("type"))
        assertEquals(5, params.getJSONObject("properties").length())
        assertEquals("prompt", params.getJSONArray("required").getString(0))
    }

    @Test
    fun `schema 不合规的工具整个丢弃并记入 rejected`() {
        val snap = snapshotOf { o ->
            val tools = o.getJSONArray("tools")
            val gen = tools.getJSONObject(0)
            val params = gen.getJSONObject("parameters")
            // type=array 缺 items：严格校验器会判不合规（不该被"修"成合法）
            params.getJSONObject("properties").put("bad", JSONObject().put("type", "array"))
        }
        val built = DshHostToolRegistry.build("dsh-tool-image-gen", snap)
        assertEquals("只有 image_upload 存活", listOf("dsh__dsh-tool-image-gen__image_upload"),
            built.entries.map { it.name })
        assertEquals(1, built.rejected.size)
        assertTrue(built.rejected[0].contains("image_gen"))
        assertTrue(built.rejected[0].contains("参数声明不被接受"))
    }

    @Test
    fun `usable 为 false 的快照不发布任何工具与提示词段`() {
        val snap = snapshotOf { o ->
            o.getJSONArray("rows").getJSONObject(0).put("status", "failed").put("error", "boom")
        }
        assertFalse(snap.usable)
        val built = DshHostToolRegistry.build("dsh-tool-image-gen", snap)
        assertTrue(built.entries.isEmpty())
        assertTrue(built.bindings.isEmpty())
        assertNull(built.promptText)
    }

    @Test
    fun `不属于 applied 行的工具不注册`() {
        val snap = snapshotOf { o ->
            val tools = o.getJSONArray("tools")
            tools.getJSONObject(0).put("plugin", "other-plugin")
        }
        assertTrue(snap.usable)
        val built = DshHostToolRegistry.build("dsh-tool-image-gen", snap)
        assertEquals(listOf("dsh__dsh-tool-image-gen__image_upload"), built.entries.map { it.name })
        assertTrue(built.rejected.any { it.contains("image_gen") && it.contains("未成功应用") })
    }

    // ═══════════ 提示词段 ═══════════

    @Test
    fun `提示词段按 order 排序_剔除 seed 与空白段_只留 applied 插件`() {
        val snap = snapshotOf { o ->
            o.put("sections", JSONArray()
                .put(JSONObject().put("name", "seed").put("order", 0).put("plugin", "(seed)").put("text", "seed-text"))
                .put(JSONObject().put("name", "b").put("order", 20).put("plugin", "image-gen").put("text", "second"))
                .put(JSONObject().put("name", "blank").put("order", 15).put("plugin", "image-gen").put("text", "   "))
                .put(JSONObject().put("name", "a").put("order", 10).put("plugin", "image-gen").put("text", " first "))
                .put(JSONObject().put("name", "stranger").put("order", 1).put("plugin", "not-applied").put("text", "nope")))
        }
        val built = DshHostToolRegistry.build("dsh-tool-image-gen", snap)
        assertEquals("first\n\nsecond", built.promptText)
        assertFalse("seed 段绝不能注入", built.promptText!!.contains("seed-text"))
        assertFalse("未 applied 插件的段不能注入", built.promptText!!.contains("nope"))
    }

    // ═══════════ 命名 / 前缀 ═══════════

    @Test
    fun `wire name 带 dsh 前缀_非法字符替换_超长截断带哈希`() {
        assertEquals("dsh__p1__a_b_c",
            DshHostToolRegistry.wireNameOf("p1", "a b.c"))
        assertEquals("dsh__my_plugin_x__tool", DshHostToolRegistry.wireNameOf("my.plugin@x", "tool"))
        assertTrue(ToolRegistry.isDshHostTool("dsh__p1__a_b_c"))
        assertFalse(ToolRegistry.isDshHostTool("mcp__p1__a"))
        assertFalse(ToolRegistry.isMcpTool("dsh__p1__a_b_c"))

        val longTool = "t".repeat(100)
        val wire = DshHostToolRegistry.wireNameOf("dsh-tool-image-gen", longTool)
        assertTrue("wire name 不能超过 64 字符：${wire.length}", wire.length <= 64)
        assertTrue(wire.startsWith("dsh__dsh-tool-image-gen__"))
        // 截断必须带哈希，避免两个前缀相同的长名撞车
        val wire2 = DshHostToolRegistry.wireNameOf("dsh-tool-image-gen", longTool + "x")
        assertTrue("两个不同长名不能撞成同一个 wire name", wire != wire2)
    }

    // ═══════════ 结果格式化 / 未知调用 ═══════════

    @Test
    fun `翻译器应答格式化成模型可读文本且失败不抛`() {
        assertEquals("done", DshHostToolRegistry.formatResult("dsh__p__t",
            """{"ok":true,"value":"done"}"""))
        assertEquals("""{"path":"a.png"}""", DshHostToolRegistry.formatResult("dsh__p__t",
            """{"ok":true,"value":{"path":"a.png"}}"""))
        assertTrue(DshHostToolRegistry.formatResult("dsh__p__t", """{"ok":true,"value":null}""")
            .contains("无返回内容"))
        assertEquals("插件工具 dsh__p__t 执行失败（UNKNOWN_TOOL）：unknown tool 't'",
            DshHostToolRegistry.formatResult("dsh__p__t",
                """{"ok":false,"code":"UNKNOWN_TOOL","error":"unknown tool 't'"}"""))
        assertEquals("raw-text", DshHostToolRegistry.formatResult("dsh__p__t", "raw-text"))
        assertTrue(DshHostToolRegistry.formatResult("dsh__p__t", "  ").isNotEmpty())
    }

    @Test
    fun `调用未注册的 wire name 返回可读说明而不是抛异常`() {
        DshHostToolRegistry.clear()
        val text = DshHostToolRegistry.call("dsh__nope__tool", JSONObject())
        assertTrue(text.contains("当前不可用"))
        assertNull(DshHostToolRegistry.promptText())
        assertTrue(DshHostToolRegistry.activeEntries().isEmpty())
    }

    // ═══════════ 动态 provider 按来源合并（MCP 与 DSH 互不覆盖） ═══════════

    private fun fakeProvider(name: String, group: String, risk: ToolRisk): ToolProvider {
        val schema = JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", "fake provider tool for merge test")
                    .put("parameters", JSONObject().put("type", "object")
                        .put("properties", JSONObject())),
            )
        val entry = ToolEntry(
            name = name,
            group = group,
            displayNameRes = R.string.ai_tool_cat_mcp,
            descriptionRes = R.string.ai_tool_cat_mcp,
            dynamicName = name,
            dynamicDescription = "fake",
            category = if (group == ToolRegistry.DOMAIN_DSH) ToolRegistry.ToolCategory.DSH
                else ToolRegistry.ToolCategory.MCP,
            risk = risk,
            contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
            schema = schema,
        )
        return object : ToolProvider {
            override val toolNames: Set<String> get() = setOf(name)
            override fun tools(): List<ToolEntry> = listOf(entry)
            override fun execute(context: Context, name: String, args: JSONObject): String = "ok"
        }
    }

    @Test
    fun `按来源合并动态 provider_MCP 与 DSH 互不覆盖`() {
        val mcp = fakeProvider("mcp__srv__tool", ToolRegistry.DOMAIN_MCP, ToolRisk.LOCAL_SIDE_EFFECT)
        val dsh = fakeProvider("dsh__plg__tool", ToolRegistry.DOMAIN_DSH, ToolRisk.EXTERNAL_SIDE_EFFECT)
        try {
            ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_MCP, listOf(mcp))
            ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_DSH, listOf(dsh))

            val both = ToolRegistry.allToolNames()
            assertTrue("MCP 工具应在表里", "mcp__srv__tool" in both)
            assertTrue("DSH 工具应在表里", "dsh__plg__tool" in both)
            assertEquals(ToolRisk.EXTERNAL_SIDE_EFFECT, ToolRegistry.riskOfOrNull("dsh__plg__tool"))
            assertEquals(ToolRegistry.DOMAIN_DSH, ToolRegistry.domainOfOrNull("dsh__plg__tool"))

            // MCP 再次发布（模拟 server 重连刷新）：不能把 DSH 的工具覆盖掉
            ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_MCP, listOf(mcp))
            assertTrue("重新发布 MCP 不应清掉 DSH 工具",
                "dsh__plg__tool" in ToolRegistry.allToolNames())

            // 注销 DSH：只撤 DSH，MCP 保留
            ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_DSH, emptyList())
            val after = ToolRegistry.allToolNames()
            assertTrue("MCP 工具应保留", "mcp__srv__tool" in after)
            assertFalse("DSH 工具应已撤下", "dsh__plg__tool" in after)
            assertNull(ToolRegistry.riskOfOrNull("dsh__plg__tool"))
        } finally {
            ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_MCP, emptyList())
            ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_DSH, emptyList())
        }
    }

    @Test
    fun `工具分类包含 DSH 且域常量已入全域`() {
        assertTrue(ToolRegistry.DOMAIN_DSH in ToolRegistry.DOMAIN_ALL)
        assertTrue(ToolRegistry.ToolCategory.entries.any { it == ToolRegistry.ToolCategory.DSH })
        assertNotNull(ToolRegistry.ToolCategory.DSH.labelRes)
    }
}
