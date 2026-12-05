package com.rokidlab.phone.glasses

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * HUD DSL 方言 v4 一致性测试（M2 spec-first 2026-12-04）。
 *
 * 向量集 = glass-theme 仓库 `docs/spec/conformance-v4.json`（主权格式的家）；
 * 本测试是 Lab 实现方对同一份向量的执行器——**Lab 不持有向量副本**，
 * 与 glass-theme 的 HudConformanceV4Test 消费同一个文件。
 * v4 覆盖：group / window / anim.loop / p.r·p.r360 / fall.dir（SPEC-v4.md）。
 *
 * 断言点路径语义见向量文件 `assertPaths` 字段（v4 新增 winStart/winEnd、
 * grp.*、gM.type、aM.loop、aM.dir）。浮点断言容差 0.01。
 * 每次跑完聚合报告全部失败用例（不是首败即停）。
 */
class HudConformanceV4Test {

    private fun abort(msg: String): Nothing = throw AssertionError(msg)

    private fun vectorFile(): File {
        val userDir = File(System.getProperty("user.dir"))
        val candidates = listOf(
            userDir.resolve("../../../glass-theme/docs/spec/conformance-v4.json"),
            userDir.resolve("../glass-theme/docs/spec/conformance-v4.json"),
            userDir.resolve("glass-theme/docs/spec/conformance-v4.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: abort("找不到 conformance-v4 向量文件（glass-theme 仓库未就位？）。候选：\n" +
                candidates.joinToString("\n") { "  ${it.absolutePath}" })
    }

    private fun valueOf(el: HudDsl.El, path: String, caseId: String): Any? {
        val seg = path.substringAfter('.')
        fun animField(anim: HudDsl.Anim, f: String): Any? = when (f) {
            "type" -> anim.type
            "period" -> anim.period
            "phase" -> anim.phase
            "speed" -> anim.speed
            "ease" -> anim.ease
            "once" -> anim.once
            "orbitR" -> anim.orbitR
            "amp" -> anim.amp
            "delay" -> anim.delay
            "reverse" -> anim.reverse
            "loop" -> anim.loop
            "dir" -> anim.dir
            // v4.1 sway 往复振荡
            "dx" -> anim.dx
            "dy" -> anim.dy
            else -> abort("$caseId 未知动画断言字段：$path")
        }
        return when {
            seg == "type" -> el.type
            seg == "x" -> el.x
            seg == "y" -> el.y
            seg == "r" -> el.r
            seg == "opacity" -> el.opacity
            // v4 时间窗（仅设置了 window 的元素导出）
            seg == "winStart" -> el.winStart
            seg == "winEnd" -> el.winEnd
            // v4 组上下文
            seg == "grp.rot" -> el.grpRot
            seg == "grp.mirror" -> el.grpMirror
            seg == "grp.scale" -> el.grpScale
            seg == "grp.pivX" -> el.grpPivX
            seg == "grp.pivY" -> el.grpPivY
            seg.startsWith("g") && seg.contains('.') -> {
                // gM.type：组级动画
                val idx = seg.substring(1).substringBefore('.').toIntOrNull()
                    ?: abort("$caseId 非法组动画断言路径：$path")
                val anim = el.grpAnims.getOrNull(idx)
                    ?: abort("$caseId 组动画断言路径越界：$path（只有 ${el.grpAnims.size} 个）")
                animField(anim, seg.substringAfter('.'))
            }
            seg.startsWith("a") -> {
                val idx = seg.substring(1).substringBefore('.').toIntOrNull()
                    ?: abort("$caseId 非法动画断言路径：$path")
                val anim = el.anims.getOrNull(idx)
                    ?: abort("$caseId 断言路径越界：$path（只有 ${el.anims.size} 个动画）")
                animField(anim, seg.substringAfter('.'))
            }
            else -> abort("$caseId 未知元素断言字段：$path")
        }
    }

    private fun assertMatches(expected: Any, actual: Any?, path: String): String? {
        return when (expected) {
            is Number -> {
                val a = (actual as? Number)?.toDouble()
                    ?: return "断言 $path：期望数字 $expected，实际 $actual"
                if (Math.abs(a - expected.toDouble()) > 0.01) {
                    "断言 $path：期望 $expected，实际 $a"
                } else null
            }
            is Boolean -> if (expected == actual) null else "断言 $path：期望 $expected，实际 $actual"
            else -> {
                if (expected.toString() == actual?.toString()) null
                else "断言 $path：期望 \"$expected\"，实际 \"${actual ?: "null"}\""
            }
        }
    }

    @Test
    fun `conformance v4 向量集全过`() {
        val root = JSONObject(vectorFile().readText())
        assertEquals("向量集方言版本须为 4", 4, root.optInt("dialect", -1))
        val cases = root.optJSONArray("cases") ?: abort("向量文件缺 cases 数组")
        val failures = mutableListOf<String>()
        var acceptCount = 0
        var rejectCount = 0

        for (i in 0 until cases.length()) {
            val c = cases.optJSONObject(i) ?: abort("case[$i] 不是对象")
            val id = c.optString("id", "case#$i")
            val title = c.optString("title", "")
            val sceneJson = (c.opt("scene") as? JSONObject)?.toString()
                ?: abort("$id 缺 scene 对象")
            val expect = c.optString("expect")

            when (expect) {
                "accept" -> {
                    acceptCount++
                    try {
                        val scene = HudDsl.parse(sceneJson)
                        val asserts = c.optJSONObject("assert")
                        if (asserts != null) {
                            for (path in asserts.keys()) {
                                val expected = asserts.opt(path)
                                val problem = when {
                                    path == "count" ->
                                        if (scene.elements.size == (expected as? Int ?: -1)) null
                                        else "断言 count：期望 $expected，实际 ${scene.elements.size}"
                                    path.startsWith("el") -> {
                                        val elIdx = path.substring(2).substringBefore('.').toIntOrNull()
                                            ?: abort("$id 非法断言路径：$path")
                                        val el = scene.elements.getOrNull(elIdx)
                                            ?: abort("$id 断言路径越界：$path（只有 ${scene.elements.size} 个元素）")
                                        assertMatches(expected, valueOf(el, path, id), "$id.$path")
                                    }
                                    else -> abort("$id 未知断言路径：$path")
                                }
                                if (problem != null) failures.add(problem)
                            }
                        }
                    } catch (e: IllegalArgumentException) {
                        failures.add("$id（$title）期望 accept 但被拒：${e.message}")
                    }
                }
                "reject" -> {
                    rejectCount++
                    try {
                        HudDsl.parse(sceneJson)
                        val kw = c.optString("rejectContains", "")
                        failures.add(
                            "$id（$title）期望 reject 但被接受${if (kw.isNotEmpty()) "（应含关键词：$kw）" else ""}",
                        )
                    } catch (e: IllegalArgumentException) {
                        val kw = c.optString("rejectContains", "")
                        if (kw.isNotEmpty() && !e.message.orEmpty().contains(kw)) {
                            failures.add("$id（$title）错误消息不含关键词「$kw」，实际：${e.message}")
                        }
                    }
                }
                else -> abort("$id 未知 expect：$expect（仅 accept/reject）")
            }
        }

        assertTrue(
            "向量集应同时覆盖 accept 与 reject（accept=$acceptCount reject=$rejectCount）",
            acceptCount > 0 && rejectCount > 0,
        )
        if (failures.isNotEmpty()) {
            throw AssertionError(
                "conformance v4 失败 ${failures.size} 条（accept=$acceptCount reject=$rejectCount）：\n" +
                    failures.joinToString("\n") { "  - $it" },
            )
        }
    }
}
