package com.rokidlab.phone.ai.verify

import com.rokidlab.phone.ai.ToolRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import java.io.File

/**
 * A1 验证层（v6.0 M1）纯 JVM 单测：三态语义 + show_image golden case + 防漂移。
 *
 * ⚠️ 断言全部指向生产代码（EffectVerifiers / ShowImageEffectChecker / localFileVerification），
 * 不在测试里复制实现（判据：给"测试通过"上假保险没有价值）。
 * Android 依赖（ProotShell 的本地路径解析）不可在 JVM 跑，其三态映射已抽成
 * [localFileVerification] 纯函数用真实临时文件断言；OkHttp 真实网络探测不进单测。
 */
class EffectVerifierTest {

    /** http 探测路径不触碰 Context，只需一个可传递的实例（ContextWrapper(null)，零 mock 依赖） */
    private val ctx: android.content.Context = android.content.ContextWrapper(null)

    /** 生产探针在字段初始化时捕获（早于任何测试改写），@After 恢复它而不是随便给个假实现 */
    private val realHttpProbe = ShowImageEffectChecker.httpProbe

    @After
    fun resetProbe() {
        // httpProbe 是全局单例字段：不恢复会把 fake 泄漏给后续用例（object 跨用例串状态教训）
        ShowImageEffectChecker.httpProbe = realHttpProbe
    }

    // ─────────────── decorateWith：三态语义 ───────────────

    @Test
    fun `未注册核验器的工具结果原样透传（零行为变化）`() {
        val raw = "已执行完毕"
        val out = EffectVerifiers.decorateWith(emptyMap(), ctx, "some_tool", JSONObject(), raw)
        assertEquals(raw, out)
    }

    @Test
    fun `核验器返回null表示不适用，结果原样透传`() {
        val raw = "没有可显示的图片：请提供图片链接"
        val out = EffectVerifiers.decorateWith(
            mapOf("show_image" to ToolEffectChecker { _, _, _ -> null }),
            ctx, "show_image", JSONObject("""{"imageUrl":"https://example.com/a.png"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `Verified不附加任何文本（成功且已核验时工具文本即诚实）`() {
        val raw = "已显示图片（手机端 + 眼镜端）"
        val out = EffectVerifiers.decorateWith(
            mapOf("t" to ToolEffectChecker { _, _, _ -> EffectVerification.Verified("ok") }),
            ctx, "t", JSONObject(), raw,
        )
        assertEquals(raw, out)
        assertFalse(out.contains(EffectVerifiers.PREFIX))
    }

    @Test
    fun `Unverified附加未核验说明且禁止模型宣称生效`() {
        val raw = "已显示图片（手机端）"
        val out = EffectVerifiers.decorateWith(
            mapOf("t" to ToolEffectChecker { _, _, _ ->
                EffectVerification.Unverified("无法探测")
            }),
            ctx, "t", JSONObject(), raw,
        )
        assertTrue(out.contains(EffectVerifiers.PREFIX))
        assertTrue(out.contains("无法探测"))
        assertTrue("必须禁止宣称生效", out.contains("不要向用户宣称效果已生效"))
    }

    @Test
    fun `Failed附加失败原因并要求如实告知`() {
        val out = EffectVerifiers.decorateWith(
            mapOf("t" to ToolEffectChecker { _, _, _ ->
                EffectVerification.Failed("图片源返回 HTTP 403")
            }),
            ctx, "t", JSONObject(), "已显示图片（手机端）",
        )
        assertTrue(out.contains("HTTP 403"))
        assertTrue("必须要求如实告知", out.contains("如实告知用户"))
        assertTrue("必须禁止宣称成功", out.contains("不要宣称已显示"))
    }

    @Test
    fun `核验器自身异常收敛为Unverified，绝不拖垮工具轮次`() {
        val out = EffectVerifiers.decorateWith(
            mapOf("t" to ToolEffectChecker { _, _, _ -> throw IllegalStateException("boom") }),
            ctx, "t", JSONObject(), "已显示图片",
        )
        assertTrue(out.startsWith("已显示图片"))
        assertTrue("异常必须变成未核验而不是吞掉", out.contains("核验器自身异常"))
        assertTrue(out.contains("IllegalStateException"))
    }

    // ─────────────── show_image golden case（封面事故同型）───────────────

    @Test
    fun `show_image成功文本加空imageUrl时如实报未核验（封面回退路径）`() {
        val out = EffectVerifiers.decorate(ctx, "show_image", JSONObject("""{"caption":"x"}"""), "已显示图片（手机端 + 眼镜端）")
        assertTrue("封面回退必须显式标未核验", out.contains("未显式传入 imageUrl"))
        assertTrue(out.contains(EffectVerifiers.PREFIX))
    }

    @Test
    fun `show_image自带失败文本不重复核验（没图可显）`() {
        val raw = "没有可显示的图片：请提供图片链接或 /mnt/lab/ 下的图片路径，或先播放一首歌"
        val out = EffectVerifiers.decorate(
            ctx, "show_image",
            JSONObject("""{"imageUrl":"https://example.com/a.png"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `show_image自带失败文本不重复核验（路径不合法）`() {
        val raw = "图片路径不合法（仅支持 http/https 链接，或 /mnt/lab/、/mnt/download/ 下已存在的图片文件）"
        val out = EffectVerifiers.decorate(
            ctx, "show_image",
            JSONObject("""{"imageUrl":"not-a-path"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `show_image眼镜未连的诚实文本仍会被核验手机端效果（也是成功声明）`() {
        ShowImageEffectChecker.httpProbe = { EffectVerification.Failed("图片源返回 HTTP 403，手机气泡将加载失败") }
        val out = EffectVerifiers.decorate(
            ctx, "show_image",
            JSONObject("""{"imageUrl":"https://example.com/a.png"}"""),
            "已在手机端显示图片；眼镜端未连接，未能同步到眼镜",
        )
        assertTrue("眼镜未连但手机源失败时必须纠正模型", out.contains("HTTP 403"))
        assertTrue(out.contains("如实告知用户"))
    }

    @Test
    fun `show_image手机气泡的图片源403时纠正模型宣称（golden case：图片加载失败但模型说已显示）`() {
        ShowImageEffectChecker.httpProbe = { EffectVerification.Failed("图片源返回 HTTP 403，手机气泡将加载失败") }
        val out = EffectVerifiers.decorate(
            ctx, "show_image",
            JSONObject("""{"imageUrl":"https://upload.wikimedia.org/x.jpg"}"""),
            "已显示图片（手机端 + 眼镜端）",
        )
        assertTrue(out.contains("HTTP 403"))
        assertTrue(out.contains("手机气泡将加载失败"))
    }

    @Test
    fun `show_image图片源可达时不附加文本（模型可放心宣称已显示）`() {
        ShowImageEffectChecker.httpProbe = { EffectVerification.Verified("图片源可达") }
        val raw = "已显示图片（手机端 + 眼镜端）"
        val out = EffectVerifiers.decorate(
            ctx, "show_image",
            JSONObject("""{"imageUrl":"https://example.com/a.png"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `show_image探测抛网络异常时收敛为核验失败文本`() {
        ShowImageEffectChecker.httpProbe = { throw java.io.IOException("timeout") }
        val out = EffectVerifiers.decorate(
            ctx, "show_image",
            JSONObject("""{"imageUrl":"https://example.com/a.png"}"""), "已显示图片（手机端）",
        )
        assertTrue("探测异常在核验器内部不能逃逸成 Unverified 泄漏", out.contains(EffectVerifiers.PREFIX))
        // decorate 的兜底把异常收敛成「核验器自身异常」——语义正确（探测失败=未能确认），
        // 文案允许是 Unverified 或 Failed，两种都如实、都不许模型宣称成功
        assertTrue(out.contains("未核验") || out.contains("核验失败"))
    }

    // ─────────────── localFileVerification：纯 JVM 真实文件 ───────────────

    @Test
    fun `本地文件三态-null解析结果判失败`() {
        val v = localFileVerification(null)
        assertTrue(v is EffectVerification.Failed)
    }

    @Test
    fun `本地文件三态-不存在判失败`() {
        val missing = File(System.getProperty("java.io.tmpdir"), "effect-verify-missing-${System.nanoTime()}.png")
        val v = localFileVerification(missing)
        assertTrue(v is EffectVerification.Failed && v.reason.contains("不存在"))
    }

    @Test
    fun `本地文件三态-0字节判失败（半截文件事故同型）`() {
        val empty = File.createTempFile("effect-verify-empty", ".png")
        try {
            val v = localFileVerification(empty)
            assertTrue(v is EffectVerification.Failed && v.reason.contains("0 字节"))
        } finally {
            empty.delete()
        }
    }

    @Test
    fun `本地文件三态-非空文件判Verified并带字节数`() {
        val f = File.createTempFile("effect-verify-ok", ".png").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            val v = localFileVerification(f)
            assertTrue(v is EffectVerification.Verified && v.note.contains("3"))
        } finally {
            f.delete()
        }
    }

    // ─────────────── glass_hud edit：P1-6 输出契约 ───────────────

    @Test
    fun `glass_hud edit 返回半截 DSL JSON 被核验失败拦住`() {
        val args = JSONObject().put("action", "edit").put("ops", org.json.JSONArray())
        val halfJson = "{\"v\":1,\"bg\":{},\"scene\":[{\"type\":\"text\""
        val out = EffectVerifiers.decorateWith(
            mapOf("glass_hud" to GlassHudEffectChecker), ctx, "glass_hud", args, halfJson,
        )
        assertTrue("半截 JSON 必须追加核验失败，不许模型当成有效结果", out.contains("核验失败"))
        assertTrue(out.contains("合法 JSON"))
    }

    @Test
    fun `glass_hud edit 返回完整 DSL JSON 不追加任何文本`() {
        val args = JSONObject().put("action", "edit").put("ops", org.json.JSONArray())
        val fullJson = "{\"v\":1,\"bg\":{},\"scene\":[]}"
        val out = EffectVerifiers.decorateWith(
            mapOf("glass_hud" to GlassHudEffectChecker), ctx, "glass_hud", args, fullJson,
        )
        assertEquals("结构完整=Verified，不追加文本烧 token", fullJson, out)
    }

    @Test
    fun `glass_hud edit 缺 scene 键被判结构失败`() {
        val args = JSONObject().put("action", "edit").put("ops", org.json.JSONArray())
        val out = EffectVerifiers.decorateWith(
            mapOf("glass_hud" to GlassHudEffectChecker), ctx, "glass_hud", args,
            "{\"v\":1,\"bg\":{}}",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("scene"))
    }

    // ─────────────── 防漂移：核验器名单 ⊆ ToolRegistry 注册表 ───────────────

    @Test
    fun `核验器key必须是已注册工具名（删工具改名时此测试红）`() {
        val known = ToolRegistry.allToolNames()
        val keys = EffectVerifiers.checkerKeys()
        assertTrue("声明表不能为空（验证层已启用）", keys.isNotEmpty())
        keys.forEach { key ->
            assertTrue("$key 不在 ToolRegistry 注册表里——工具被删/改名后核验器成了死条目", key in known)
        }
    }
}
