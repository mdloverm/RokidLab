package com.rokidlab.phone.ai

import com.rokidlab.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [GroupToolPresets]（分组工具预设，2026-12-16）纯 JVM 单测。
 *
 * 锁住四类契约：
 *  1. **作用域与 UI 同口径**：预设只碰 `!hidden && category != MCP` 的工具
 *     （hidden 是内部机制不该被静默砍掉、MCP 走 server 粒度收窄）；
 *  2. **每套预设的松紧度符合文案**：按真实 [ToolRegistry] 抽样的「该留/该弃」双面断言，
 *     外加「引用的工具名必须真实存在」—— 防止工具改名后断言悄悄恒真；
 *  3. **套用 = 整体替换、选中态 = 推导**：`matched` 只在排除表**正好等于**某预设时命中，
 *     手工微调后必须回到 null（界面说的要和实际生效的一致）；
 *  4. **产物可直接吃进分组收窄**：[GroupToolScope.resolve] 拿到的就是同一套排除表，
 *     且文案在中文/英文语言包里都齐全。
 */
class GroupToolPresetsTest {

    private val facts: List<GroupToolPresets.ToolFact> by lazy { GroupToolPresets.facts() }
    private val factNames: Set<String> by lazy { facts.map { it.name }.toSet() }

    private fun excluded(p: GroupToolPresets.Preset): Set<String> =
        GroupToolPresets.excludedFor(p, facts)

    private fun kept(p: GroupToolPresets.Preset): Set<String> =
        facts.filter { p.keeps(it.category, it.risk) }.map { it.name }.toSet()

    @Test
    fun `预设引用的工具名都真实存在于事实表`() {
        assertTrue("工具表不应为空（否则下面的断言全成了空跑）", facts.size >= 30)
        val referenced = listOf(
            "search_web", "get_current_time", "list_files", "read_text_file",
            "search_knowledge_base", "get_weather", "edit_text_file", "save_summary_txt",
            "run_shell", "save_code_file", "delete_file", "delete_knowledge_doc",
            "call_phone", "set_phone_volume", "send_sms", "manage_timer", "create_goal",
            "show_image", "read_clipboard", "get_phone_status", "launch_glasses_app",
        )
        val missing = referenced.filterNot { it in factNames }
        assertTrue("引用的工具名已不在工具表里（改名了？请同步本测试）：$missing", missing.isEmpty())
    }

    @Test
    fun `事实表排除隐藏工具与 MCP 工具`() {
        // 生产事实表：hidden 与 MCP 都不该出现
        listOf("clear_agent_task", "get_agent_status", "read_recent_logs", "get_cover_image").forEach {
            assertFalse("隐藏工具 $it 不应进预设事实表", it in factNames)
        }
        assertTrue("MCP 工具（mcp__ 前缀）不应进预设事实表", factNames.none { it.startsWith("mcp__") })

        // 假数据同样过滤：过滤条件在 factsOf 里，不依赖 ToolRegistry
        val metas = listOf(
            meta("normal_tool", ToolRegistry.ToolCategory.FILES, hidden = false),
            meta("hidden_tool", ToolRegistry.ToolCategory.FILES, hidden = true),
            meta("mcp_tool", ToolRegistry.ToolCategory.MCP, hidden = false),
            meta("unknown_risk_tool", ToolRegistry.ToolCategory.FILES, hidden = false),
        )
        val out = GroupToolPresets.factsOf(metas) { name ->
            if (name == "unknown_risk_tool") null else ToolRisk.LOCAL_SIDE_EFFECT
        }
        assertEquals(listOf("normal_tool"), out.map { it.name })
        assertEquals(ToolRisk.LOCAL_SIDE_EFFECT, out.single().risk)
    }

    @Test
    fun `每套预设的排除集都是事实表子集且不是空转`() {
        val all = factNames
        GroupToolPresets.Preset.entries.forEach { p ->
            val ex = excluded(p)
            assertTrue("${p.id} 的排除集逃出了事实表：${ex - all}", all.containsAll(ex))
            if (p == GroupToolPresets.Preset.CHAT) {
                assertEquals("纯聊天应当排除全部可见工具", all, ex)
                assertTrue("纯聊天不该保留任何工具", kept(p).isEmpty())
            } else {
                assertTrue("${p.id} 至少要排除一个工具（否则预设没意义）", ex.isNotEmpty())
                assertTrue("${p.id} 不能把所有工具都排除（否则与纯聊天重复）", ex.size < all.size)
                assertTrue("${p.id} 应当至少保留一个工具", kept(p).isNotEmpty())
            }
            // 排除集与保留集互补、无重叠
            assertEquals(all, ex + kept(p))
            assertTrue(ex.intersect(kept(p)).isEmpty())
        }
    }

    @Test
    fun `只读顾问只留只读档`() {
        val p = GroupToolPresets.Preset.READ_ONLY_ADVISOR
        val k = kept(p)
        // 正例：各类只读（联网、时间、文件、知识库、设备状态）
        listOf("search_web", "get_current_time", "list_files", "read_text_file", "get_phone_status").forEach {
            assertTrue("$it 应被只读顾问保留", it in k)
        }
        // 反例：任何有副作用的（本机 / 外部）
        listOf("call_phone", "send_sms", "save_code_file", "edit_text_file", "run_shell").forEach {
            assertTrue("$it 应被只读顾问排除", it in excluded(p))
        }
        // 规则自洽：保留集里不存在非只读档
        assertEquals(ToolRisk.READ_ONLY, facts.first { it.name == "search_web" }.risk)
        assertTrue(kept(p).all { n -> facts.first { it.name == n }.risk == ToolRisk.READ_ONLY })
    }

    @Test
    fun `查资料只留信息联网与文件两类只读`() {
        val p = GroupToolPresets.Preset.RESEARCH
        listOf("search_web", "read_text_file", "search_knowledge_base").forEach {
            assertTrue("$it 应被查资料保留", it in kept(p))
        }
        // 设备状态类只读被排除（查资料不需要读剪贴板/通知）
        listOf("read_clipboard", "get_phone_status").forEach {
            assertTrue("$it 应被查资料排除", it in excluded(p))
        }
        // 写类与设备控制被排除
        listOf("save_code_file", "edit_text_file", "call_phone", "run_shell").forEach {
            assertTrue("$it 应被查资料排除", it in excluded(p))
        }
    }

    @Test
    fun `文件与写作排掉外部副作用`() {
        val p = GroupToolPresets.Preset.FILES_WRITING
        listOf("search_web", "read_text_file", "edit_text_file", "save_summary_txt").forEach {
            assertTrue("$it 应被文件与写作保留", it in kept(p))
        }
        // 外部副作用（不可撤销的删除）被排除，哪怕同属文件/知识库类别
        listOf("delete_file", "delete_knowledge_doc").forEach {
            assertTrue("$it 应被文件与写作排除", it in excluded(p))
        }
        // 设备控制与本机执行被排除
        listOf("call_phone", "run_shell").forEach {
            assertTrue("$it 应被文件与写作排除", it in excluded(p))
        }
    }

    @Test
    fun `控设备留手机眼镜媒体定时目标加全部只读`() {
        val p = GroupToolPresets.Preset.DEVICE
        listOf(
            "call_phone", "set_phone_volume", "launch_glasses_app",
            "manage_timer", "create_goal", "show_image",
            "get_weather", // 只读查询也留（控设备的"+"部分）
        ).forEach {
            assertTrue("$it 应被控设备保留", it in kept(p))
        }
        listOf("run_shell", "save_code_file", "edit_text_file").forEach {
            assertTrue("$it 应被控设备排除", it in excluded(p))
        }
    }

    @Test
    fun `开发者排掉手机与眼镜控制`() {
        val p = GroupToolPresets.Preset.DEVELOPER
        listOf("search_web", "read_text_file", "save_code_file", "run_shell").forEach {
            assertTrue("$it 应被开发者保留", it in kept(p))
        }
        listOf(
            "call_phone", "set_phone_volume", "manage_timer",
            "show_image", "create_goal",
        ).forEach {
            assertTrue("$it 应被开发者排除", it in excluded(p))
        }
    }

    @Test
    fun `套用即整体替换 选中态由排除表推导`() {
        val device = GroupToolPresets.apply(GroupToolPresets.Preset.DEVICE, facts)
        val research = GroupToolPresets.apply(GroupToolPresets.Preset.RESEARCH, facts)

        // 未收窄 → 没有预设选中
        assertNull(GroupToolPresets.matched(emptySet(), facts))
        // 与某预设完全相等 → 命中它
        assertEquals(GroupToolPresets.Preset.DEVICE, GroupToolPresets.matched(device, facts))
        assertEquals(GroupToolPresets.Preset.RESEARCH, GroupToolPresets.matched(research, facts))
        // 手工微调后（多排除一个 / 少排除一个）→ 不再命中任何预设
        // 前提断言：挑的必须是「控设备本来保留 / 本来排除」的名字，否则 +/− 是空操作
        assertTrue("前提：call_phone 本在控设备保留集里", "call_phone" !in device)
        assertTrue("前提：run_shell 本在控设备排除集里", "run_shell" in device)
        assertNull(GroupToolPresets.matched(device + "call_phone", facts))
        assertNull(GroupToolPresets.matched(device - "run_shell", facts))
        // 两套不同预设的排除表互不相交到"相等"的程度（各自不同）
        assertTrue(device != research)
        // apply 与 excludedFor 同一口径
        assertEquals(device, GroupToolPresets.excludedFor(GroupToolPresets.Preset.DEVICE, facts))
    }

    @Test
    fun `预设产物可直接作为分组收窄范围`() {
        val scope = GroupToolScope.resolve(
            groupId = "g-preset",
            disabledTools = GroupToolPresets.apply(GroupToolPresets.Preset.RESEARCH, facts),
            disabledMcpServers = emptySet(),
        ) { emptySet() }
        assertNotNull("套用预设后必然产生非空收窄范围", scope)
        assertTrue("写类工具被收窄", scope!!.excludes("save_code_file"))
        assertFalse("查资料类工具不受影响", scope.excludes("search_web"))
    }

    @Test
    fun `预设文案中英两份都齐全`() {
        val keys = listOf(
            "chat_groups_preset_section", "chat_groups_preset_hint",
        ) + GroupToolPresets.Preset.entries.flatMap { preset ->
            // 由 R.string 的字段名反查键名：避免测试手抄键名与实现漂移
            listOf(keyOf(preset.nameRes), keyOf(preset.descRes))
        }
        assertTrue("键名解析不应为空", keys.all { it.isNotBlank() })
        listOf("values", "values-en").forEach { dir ->
            val raw = findFile("src/main/res/$dir/strings.xml").readText()
            keys.forEach { k ->
                val m = Regex("""<string\s+name="${Regex.escape(k)}"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
                    .find(raw)
                assertTrue("$dir 缺少字符串键 $k", m != null)
                assertTrue("$dir 的 $k 不能是空串", (m?.groupValues?.get(1)?.trim() ?: "").isNotEmpty())
            }
        }
    }

    /** R.string 的 int 值 → 字段名（借反射把资源 ID 还原成键名，测试不手抄键） */
    private fun keyOf(id: Int): String =
        R.string::class.java.declaredFields.firstOrNull { f ->
            runCatching { f.getInt(null) == id }.getOrDefault(false)
        }?.name ?: ""

    private fun meta(
        name: String,
        category: ToolRegistry.ToolCategory,
        hidden: Boolean,
    ) = ToolRegistry.ToolMeta(
        name = name,
        group = ToolRegistry.DOMAIN_FILES,
        displayNameRes = 0,
        descriptionRes = 0,
        category = category,
        hidden = hidden,
    )

    /** 单测的工作目录可能是模块目录，也可能是仓库根 —— 沿父目录向上找 */
    private fun findFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(6) {
            val f = File(dir, relative)
            if (f.isFile) return f
            dir = dir?.parentFile
        }
        error("cannot locate $relative from ${System.getProperty("user.dir")}")
    }
}
