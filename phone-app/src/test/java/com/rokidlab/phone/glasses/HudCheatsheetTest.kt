package com.rokidlab.phone.glasses

import com.rokidlab.phone.ai.SkillMarkdown
import com.rokidlab.phone.ai.tools.GlassHudToolProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * HUD 创作规范的防腐烂测试（2026-10-24 反同构改版 → 2026-10-25 skill 化拆分 →
 * 2026-10-30 底层框架化重写，docs/hud-dsl-framework.md 决策 2）。
 *
 * 2026-10-30 决策 2（技能层=能力手册+防趋同铁律）：删除构图范式轮换清单、动画编排
 * 建议等**正向套路**（它们是软预设，把产出拉向技能作者的风格先验）；新增「意象→设计
 * 决策」推理链（构图/配色/动效必须能回溯到用户当轮意象）。本测试同步换岗：
 *  - 防趋同机制（黑名单/多样性铁律/正交示例/推理纪律）误删即红；
 *  - **正向套路回流即红**（assertFalse 构图范式/编排——防止将来改技能时把删掉的东西加回来）。
 *
 * 2026-10-25 skill 化（用户定调：DSL 做框架，规范做成可升级 skill，各改各的）后
 * 规范分居两处，本测试按新划界各守一边：
 *  - **hud-design SKILL.md**（assets/skills/hud-design/，经 load_skill 按需加载）：
 *    推理纪律 / 黑名单 / 多样性铁律 / 正交示例 / 数据能力映射 / 参考工作流 / scene 一致性；
 *  - **GlassHudToolProvider.DSL_CHEATSHEET**（工具描述，与解析器同版本）：
 *    只留最小语法集（版本强耦合，不能进独立仓库——上游 skill 与 App 内解析器
 *    版本错配会写出被拒的 DSL）。
 *
 * 锁定的硬契约：
 *  A. SKILL.md 防趋同要素在位、正向套路不回流（将来改技能误删/回流即红）；
 *  B. 三个正交示例 JSON 必须能被 HudDsl.parse 原样接受（示例语法腐烂即红——
 *     模型会照抄示例，示例错了比没有示例更糟）；
 *  C. 技能名与 glass_hud 描述的 load_skill 纪律互相咬合（改名/删纪律即红——
 *     模型跳过 load 就直接凭语法骨架产出，反同构修复全部作废）；
 *  D. 技能正文 ≤ 全文加载阈值（防膨胀退化成目录模式，每次设计多 1-2 轮 load）。
 */
class HudCheatsheetTest {

    private val cheatsheet: String get() = GlassHudToolProvider.DSL_CHEATSHEET

    /**
     * hud-design SKILL.md 全文。
     *
     * 路径双候选：Gradle 单元测试的 cwd 可能是 phone-app/（AGP 默认）或仓库根，
     * 两种都试；找不到直接 fail 并打出 cwd（静默跳过等于没有断言）。
     */
    private val skillMd: String
        get() {
            val f = listOf(
                File("src/main/assets/skills/hud-design/SKILL.md"),
                File("phone-app/src/main/assets/skills/hud-design/SKILL.md"),
            ).firstOrNull { it.isFile }
                ?: error("找不到 hud-design SKILL.md（cwd=${File("").absolutePath}）")
            return f.readText(Charsets.UTF_8)
        }

    private val skillDoc: SkillMarkdown.ParsedSkill
        get() = SkillMarkdown.parse(skillMd)
            ?: error("hud-design SKILL.md 解析失败（frontmatter 不合法）")

    @Test
    fun `防趋同机制与推理纪律在位`() {
        val cs = skillMd
        assertTrue("创作纪律（意象推理链）区块缺失", cs.contains("创作纪律"))
        assertTrue("意象推导要求缺失（决策2新增：设计必须回溯到用户当轮意象）", cs.contains("意象线索"))
        assertTrue("写实度判断缺失（2026-12-04：矢量细描=简笔画重灾区，实体走 image/剪影概括）", cs.contains("写实度判断"))
        assertTrue("默认套路黑名单缺失", cs.contains("默认套路黑名单"))
        assertTrue("多样性铁律缺失", cs.contains("多样性铁律"))
    }

    @Test
    fun `参考工作流与预算在位且正向套路不回流`() {
        val cs = skillMd
        assertTrue("参考图工作流缺失", cs.contains("参考图工作流"))
        assertTrue("检索链缺失（search_web→fetch_webpage→hud_image）", cs.contains("search_web"))
        assertTrue("动画预算明示缺失（模型会自发保守）", cs.contains("48"))
        // 决策2（2026-10-30）：构图范式轮换清单与动画编排建议是正向套路，已删、不得回流
        assertFalse("构图范式轮换清单是正向套路，不得回流", cs.contains("构图范式"))
        assertFalse("动画编排建议是正向套路，不得回流", cs.contains("编排"))
    }

    @Test
    fun `正交构图示例四个且可解析`() {
        // 示例行形如 "A 阵列重复·数字雨：{json}"，JSON 到行尾为止
        val examples = skillMd.lines()
            .filter { it.startsWith("A ") || it.startsWith("B ") || it.startsWith("C ") || it.startsWith("D ") }
            .map { line -> line.substringAfter("：").trim() }
        assertEquals("正交示例应为 4 个（A/B/C/D）", 4, examples.size)
        examples.forEachIndexed { idx, json ->
            assertTrue("示例 ${'A' + idx} 不是 JSON 对象开头", json.startsWith("{\"v\":1"))
            // 解析失败会抛 IllegalArgumentException —— 示例语法腐烂即红
            val scene = HudDsl.parse(json)
            assertTrue("示例 ${'A' + idx} 解析后场景为空", scene.elements.isNotEmpty())
        }
    }

    @Test
    fun `示例覆盖不同构图范式`() {
        // 四个示例必须来自不同范式且动用不同元素族——同质化的示例矩阵没有存在意义
        val a = skillMd.lines().first { it.startsWith("A ") }
        val b = skillMd.lines().first { it.startsWith("B ") }
        val c = skillMd.lines().first { it.startsWith("C ") }
        val d = skillMd.lines().first { it.startsWith("D ") }
        assertTrue("A 应用宏实例（阵列重复范式）", a.contains("macros") && a.contains("\"use\""))
        assertTrue("B 应用表达式波形（极简单线范式）", b.contains("expr:") && b.contains("\"line\""))
        assertTrue("C 应用数据绑定（角落栖息范式）", c.contains("\"bind\"") && c.contains("zone\":\"B\""))
        assertTrue(
            "D 应用剪影概括（分层 polygon + 局部动画——矢量侧最强画风）",
            d.contains("polygon") && d.contains("fillInk") && d.contains("anim"),
        )
    }

    @Test
    fun `scene 一致性纪律在位`() {
        // 2026-10-25 实测失守：用户「在眼镜预览」（动作词）被模型当新创作重新生成 scene
        val cs = skillMd
        assertTrue("scene 一致性纪律缺失", cs.contains("禁止重新生成 scene"))
        assertTrue("动作词清单缺失", cs.contains("预览/试戴/上屏/保存"))
        assertTrue("多样性铁律作用边界缺失（帮凶未堵）", cs.contains("作用边界"))
    }

    @Test
    fun `技能正文在全文加载阈值内`() {        // >12000 字符会退化成「章节目录 + load_skill_section 分章取」，
        // 每次设计主题多 1-2 轮 LLM 往返 —— 预算纪律钉死在这里
        val body = skillDoc.body
        assertTrue(
            "SKILL.md 正文 ${body.length} 字符超过全文加载阈值 ${SkillMarkdown.MAX_INLINE_CHARS}，" +
                "会退化成目录模式（请精简或拆分）",
            body.length <= SkillMarkdown.MAX_INLINE_CHARS,
        )
    }

    @Test
    fun `技能名与工具描述纪律互相咬合`() {
        // 工具描述里的 load_skill(name="hud-design") 与 SKILL.md frontmatter 名必须一致：
        // 改名任何一侧而不同步改另一侧，模型 load 不到技能 ⇒ 静默退化
        assertEquals("hud-design", skillDoc.name)
        assertTrue("description 缺少 HUD 命中词", skillDoc.description.contains("HUD"))
        val entry = GlassHudToolProvider.tools().first { it.name == "glass_hud" }
        val desc = entry.schema.getJSONObject("function").getString("description")
        assertTrue("glass_hud 描述缺少 load_skill 纪律", desc.contains("load_skill"))
        assertTrue("glass_hud 描述的 load_skill 未点名 hud-design", desc.contains("hud-design"))
        // 语法骨架必须仍在工具速查里（与解析器同版本的那一半不能误删）
        assertTrue("语法段被误删", cheatsheet.contains("【语法"))
        assertTrue("语法段缺少 anim 行", cheatsheet.contains("anim"))
    }

    @Test
    fun `offset 位移与 head IMU 键在位`() {
        // 2026-10-26 as=offset：模型要能从速查里发现 head_yaw/head_pitch 与 key2/amp 写法
        val cs = GlassHudToolProvider.DSL_CHEATSHEET
        assertTrue("offset 映射缺失", cs.contains("offset(数据位移"))
        assertTrue("head_yaw 键缺失", cs.contains("head_yaw"))
        assertTrue("head_pitch 键缺失", cs.contains("head_pitch"))
        assertTrue("key2 双轴写法缺失", cs.contains("key2"))
        assertTrue("amp 负值反向语义缺失", cs.contains("负值=反向"))
    }

    @Test
    fun `ext 动态键在速查与工具描述咬合`() {
        // 2026-10-27 P1-2 ext.*：bind 侧（速查键表）与写入侧（hud_display schema）必须同时在位——
        // 缺一侧模型就会发现不了这条数据通路
        val cs = GlassHudToolProvider.DSL_CHEATSHEET
        assertTrue("ext 键表缺失", cs.contains("ext.名字"))
        val hudDisplay = GlassHudToolProvider.tools().first { it.name == "hud_display" }
        val desc = hudDisplay.schema.getJSONObject("function").getString("description")
        assertTrue("hud_display 描述缺 data 参数说明", desc.contains("data"))
        val props = hudDisplay.schema.getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
        assertTrue("hud_display schema 缺 data 属性", props.has("data"))
        // required 必须不含 text（模型只更新 ext 数据时不能被迫传 text，空串会误清 tool_result）
        val required = hudDisplay.schema.getJSONObject("function").getJSONObject("parameters").optJSONArray("required")
        assertTrue("hud_display required 必须为空（text/data 至少其一在 execute 校验）", required == null || required.length() == 0)
    }

    @Test
    fun `歌词逐字 fadeMs 与 lc 预留键在位`() {
        // 2026-10-29 歌词逐字数据流：bind 侧 fadeMs 参数与 ext.lc0~7 预留键必须在速查里——
        // 缺了模型就不知道这条「新字进、老字淡出」特效的数据通路
        val cs = GlassHudToolProvider.DSL_CHEATSHEET
        assertTrue("fadeMs 参数说明缺失", cs.contains("fadeMs"))
        assertTrue("lc0 预留键说明缺失", cs.contains("ext.lc0"))
        assertTrue("lc7 预留键说明缺失", cs.contains("ext.lc7"))
        assertTrue("fadeMs 范围缺失（100..10000）", cs.contains("100..10000"))
    }
}
