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
    private val realClipboardProbe = WriteClipboardEffectChecker.clipboardTextProbe
    private val realFileSizeProbe = DownloadFileEffectChecker.fileSizeProbe
    private val realEventTitleProbe = ManageCalendarEffectChecker.eventTitleProbe
    private val realProjectFileProbe = projectFileProbe
    private val realDownloadFileProbe = downloadFileProbe
    private val realUnzipDirProbe = unzipDirProbe
    private val realDeleteEventProbe = DeleteCalendarEventEffectChecker.eventTitleProbe
    private val realUpdateEventProbe = UpdateCalendarEventEffectChecker.eventTitleProbe
    private val realScriptExistsProbe = scriptExistsProbe
    private val realGoalStatusProbe = goalStatusProbe
    private val realProactiveFeatureProbe = proactiveFeatureProbe
    private val realTaskCardProbe = taskCardProbe

    @After
    fun resetProbe() {
        // 这些都是全局单例字段：不恢复会把 fake 泄漏给后续用例（object 跨用例串状态教训）
        ShowImageEffectChecker.httpProbe = realHttpProbe
        WriteClipboardEffectChecker.clipboardTextProbe = realClipboardProbe
        DownloadFileEffectChecker.fileSizeProbe = realFileSizeProbe
        ManageCalendarEffectChecker.eventTitleProbe = realEventTitleProbe
        projectFileProbe = realProjectFileProbe
        downloadFileProbe = realDownloadFileProbe
        unzipDirProbe = realUnzipDirProbe
        DeleteCalendarEventEffectChecker.eventTitleProbe = realDeleteEventProbe
        UpdateCalendarEventEffectChecker.eventTitleProbe = realUpdateEventProbe
        scriptExistsProbe = realScriptExistsProbe
        goalStatusProbe = realGoalStatusProbe
        proactiveFeatureProbe = realProactiveFeatureProbe
        taskCardProbe = realTaskCardProbe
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

    // ─────────────── 第二批：write_clipboard ───────────────

    @Test
    fun `write_clipboard读回内容一致时不追加文本`() {
        WriteClipboardEffectChecker.clipboardTextProbe = { "明天下午三点开会，记得带资料" }
        val raw = "已复制到剪贴板：明天下午三点开会（共 14 字）"
        val out = EffectVerifiers.decorate(
            ctx, "write_clipboard", JSONObject("""{"text":"明天下午三点开会，记得带资料"}"""), raw,
        )
        assertEquals("内容一致=Verified，不追加", raw, out)
    }

    @Test
    fun `write_clipboard读回内容串台时纠正模型（golden case）`() {
        WriteClipboardEffectChecker.clipboardTextProbe = { "上一条复制的完全不相干内容" }
        val out = EffectVerifiers.decorate(
            ctx, "write_clipboard", JSONObject("""{"text":"银行卡号 6222 0000 1234 5678"}"""),
            "已复制到剪贴板：银行卡号 6222 0000…（共 21 字）",
        )
        assertTrue("串台必须追加核验失败", out.contains("核验失败"))
        assertTrue(out.contains("复制的内容可能不对"))
    }

    @Test
    fun `write_clipboard读不到剪贴板时报未核验而非失败`() {
        WriteClipboardEffectChecker.clipboardTextProbe = { null }
        val out = EffectVerifiers.decorate(
            ctx, "write_clipboard", JSONObject("""{"text":"测试"}"""), "已复制到剪贴板：测试（共 2 字）",
        )
        assertTrue("读不到不等于写失败", out.contains("未核验"))
        assertFalse(out.contains("核验失败"))
    }

    @Test
    fun `write_clipboard失败文本原样透传不重复核验`() {
        val raw = "请提供要复制到剪贴板的内容"
        val out = EffectVerifiers.decorate(ctx, "write_clipboard", JSONObject(), raw)
        assertEquals(raw, out)
    }

    // ─────────────── 第二批：download_file ───────────────

    @Test
    fun `download_file落盘非空时不追加文本`() {
        DownloadFileEffectChecker.fileSizeProbe = { _, _ -> 245760L }
        val raw = "已下载 report.pdf（240 KB）到「手机存储/Download/」。"
        val out = EffectVerifiers.decorate(
            ctx, "download_file", JSONObject("""{"url":"https://x/report.pdf"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `download_file落盘0字节时纠正模型（golden case：残文件）`() {
        DownloadFileEffectChecker.fileSizeProbe = { _, _ -> 0L }
        val out = EffectVerifiers.decorate(
            ctx, "download_file", JSONObject("""{"url":"https://x/report.pdf"}"""),
            "已下载 report.pdf（0 B）到「手机存储/Download/」。",
        )
        assertTrue("0 字节残文件必须判失败", out.contains("核验失败"))
        assertTrue(out.contains("0 字节"))
    }

    @Test
    fun `download_file查不到文件时报未核验`() {
        DownloadFileEffectChecker.fileSizeProbe = { _, _ -> null }
        val out = EffectVerifiers.decorate(
            ctx, "download_file", JSONObject("""{"url":"https://x/a.zip"}"""),
            "已下载 a.zip（1 MB）到「手机存储/Download/」。",
        )
        assertTrue(out.contains("未核验"))
    }

    @Test
    fun `download_file失败文本原样透传`() {
        val raw = "下载失败（连接超时）。请确认链接可直接访问后重试。"
        val out = EffectVerifiers.decorate(ctx, "download_file", JSONObject(), raw)
        assertEquals(raw, out)
    }

    // ─────────────── 第二批：manage_calendar ───────────────

    @Test
    fun `manage_calendar创建后日历能查到时不追加文本`() {
        ManageCalendarEffectChecker.eventTitleProbe = { _, _ -> CalendarEventState(true) }
        val raw = "已创建日程「团队会议」：12月17日 15:00 开始，时长 60 分钟"
        val out = EffectVerifiers.decorate(
            ctx, "manage_calendar", JSONObject("""{"action":"create","title":"团队会议"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `manage_calendar创建后日历查不到时纠正模型（golden case）`() {
        ManageCalendarEffectChecker.eventTitleProbe = { _, _ -> CalendarEventState(false) }
        val out = EffectVerifiers.decorate(
            ctx, "manage_calendar", JSONObject("""{"action":"create","title":"团队会议"}"""),
            "已创建日程「团队会议」：12月17日 15:00 开始，时长 60 分钟",
        )
        assertTrue("日程查不到必须判失败", out.contains("核验失败"))
        assertTrue(out.contains("日历里查不到"))
    }

    @Test
    fun `manage_calendar查询动作不核验（本就诚实）`() {
        val raw = "明天的日程：\n1. 15:00 团队会议"
        val out = EffectVerifiers.decorate(
            ctx, "manage_calendar", JSONObject("""{"action":"query"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `manage_calendar无权限查询时报未核验`() {
        ManageCalendarEffectChecker.eventTitleProbe = { _, _ -> null }
        val out = EffectVerifiers.decorate(
            ctx, "manage_calendar", JSONObject("""{"action":"create","title":"健身"}"""),
            "已创建日程「健身」：12月18日 19:00 开始，时长 60 分钟",
        )
        assertTrue(out.contains("未核验"))
    }

    // ─────────────── 第三批：文件写入类 + 日历删改（判据修正后扩面） ───────────────

    @Test
    fun `verifyFileWritten_存在且非空_Verified`() {
        val r = verifyFileWritten("demo/index.ink", FileState(true, 2048L))
        assertTrue(r is EffectVerification.Verified)
    }

    @Test
    fun `verifyFileWritten_不存在_Failed`() {
        val r = verifyFileWritten("demo/index.ink", FileState(false, 0L))
        assertTrue(r is EffectVerification.Failed)
    }

    @Test
    fun `verifyFileWritten_零字节残文件_Failed`() {
        val r = verifyFileWritten("demo/index.ink", FileState(true, 0L))
        assertTrue(r is EffectVerification.Failed)
    }

    @Test
    fun `verifyFileWritten_探测不可用_Unverified`() {
        val r = verifyFileWritten("demo/index.ink", null)
        assertTrue(r is EffectVerification.Unverified)
    }

    @Test
    fun `verifyFileMoved_源消失且目标非空_Verified`() {
        val r = verifyFileMoved("a.txt", "b.txt", FileState(false, 0L), FileState(true, 100L))
        assertTrue(r is EffectVerification.Verified)
    }

    @Test
    fun `verifyFileMoved_源仍在_Failed`() {
        val r = verifyFileMoved("a.txt", "b.txt", FileState(true, 100L), FileState(true, 100L))
        assertTrue(r is EffectVerification.Failed)
    }

    @Test
    fun `verifyFileMoved_目标不存在_Failed`() {
        val r = verifyFileMoved("a.txt", "b.txt", FileState(false, 0L), FileState(false, 0L))
        assertTrue(r is EffectVerification.Failed)
    }

    @Test
    fun `verifyFileMoved_探测不可用_Unverified`() {
        val r = verifyFileMoved("a.txt", "b.txt", null, FileState(true, 100L))
        assertTrue(r is EffectVerification.Unverified)
    }

    @Test
    fun `verifyUnzipClaim_目录含非空文件_Verified`() {
        assertTrue(verifyUnzipClaim("out", FileState(true, 512L)) is EffectVerification.Verified)
    }

    @Test
    fun `verifyUnzipClaim_目录不存在_Failed`() {
        assertTrue(verifyUnzipClaim("out", FileState(false, 0L)) is EffectVerification.Failed)
    }

    @Test
    fun `verifyUnzipClaim_空目录_Failed`() {
        assertTrue(verifyUnzipClaim("out", FileState(true, 0L)) is EffectVerification.Failed)
    }

    @Test
    fun `verifyCalendarDeletion_事件已消失_Verified`() {
        assertTrue(verifyCalendarDeletion("旧会议", CalendarEventState(false)) is EffectVerification.Verified)
    }

    @Test
    fun `verifyCalendarDeletion_事件仍在_Failed`() {
        val r = verifyCalendarDeletion("旧会议", CalendarEventState(true))
        assertTrue(r is EffectVerification.Failed)
    }

    @Test
    fun `edit_text_file写入后探测到非空文件_不追加文本`() {
        projectFileProbe = { _, _, _ -> FileState(true, 300L) }
        val raw = "已覆盖「demo/pages/index.ink」（120 → 300 字符）。"
        val out = EffectVerifiers.decorate(
            ctx, "edit_text_file", JSONObject("""{"project":"demo","path":"pages/index.ink"}"""), raw,
        )
        assertEquals(raw, out)
    }

    @Test
    fun `edit_text_file宣称写入但文件0字节_纠正模型（golden case）`() {
        projectFileProbe = { _, _, _ -> FileState(true, 0L) }
        val out = EffectVerifiers.decorate(
            ctx, "edit_text_file", JSONObject("""{"project":"demo","path":"pages/index.ink"}"""),
            "已覆盖「demo/pages/index.ink」（120 → 300 字符）。",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("0 字节"))
    }

    @Test
    fun `apply_patch失败文本原样透传`() {
        val raw = "补丁失败：「x.txt」不存在。⚠️ 新建文件请用 operation=create。"
        assertEquals(raw, EffectVerifiers.decorate(ctx, "apply_patch", JSONObject(), raw))
    }

    @Test
    fun `move_file源仍在_纠正模型`() {
        projectFileProbe = { _, _, path -> if (path == "from.txt") FileState(true, 100L) else FileState(true, 100L) }
        val out = EffectVerifiers.decorate(
            ctx, "move_file", JSONObject("""{"project":"demo","from":"from.txt","to":"to.txt"}"""),
            "已移动「from.txt」→「to.txt」（项目镜像内，不可通过撤销恢复）",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("源文件仍在"))
    }

    @Test
    fun `move_file源消失目标非空_不追加文本`() {
        projectFileProbe = { _, _, path -> if (path == "from.txt") FileState(false, 0L) else FileState(true, 100L) }
        val raw = "已移动「from.txt」→「to.txt」（项目镜像内）。"
        assertEquals(
            raw,
            EffectVerifiers.decorate(
                ctx, "move_file", JSONObject("""{"project":"demo","from":"from.txt","to":"to.txt"}"""), raw,
            ),
        )
    }

    @Test
    fun `zip_files下载目录查不到压缩包_纠正模型`() {
        downloadFileProbe = { _, _ -> null }
        val out = EffectVerifiers.decorate(
            ctx, "zip_files", JSONObject("""{"project":"demo"}"""),
            "已打包「demo」的 3 个文件（原始 1 KB）为「手机存储/Download/demo.zip」。",
        )
        assertTrue(out.contains("未核验"))
    }

    @Test
    fun `save_summary_txt查到非空文件_不追加文本`() {
        downloadFileProbe = { _, _ -> FileState(true, 800L) }
        val raw = "总结已保存为 txt 文件：测试总结.txt（位于系统下载目录），并已存入知识库。"
        assertEquals(
            raw,
            EffectVerifiers.decorate(ctx, "save_summary_txt", JSONObject("""{"title":"测试总结"}"""), raw),
        )
    }

    @Test
    fun `unzip_file解压目录为空_纠正模型`() {
        unzipDirProbe = { _, _ -> FileState(true, 0L) }
        val out = EffectVerifiers.decorate(
            ctx, "unzip_file", JSONObject("""{"zipPath":"app.zip"}"""),
            "已解压 5 个文件到「手机存储/Download/app/」（解压后 2 MB）。",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("没有非空文件"))
    }

    @Test
    fun `delete_calendar_event删后仍查得到_纠正模型（golden case）`() {
        DeleteCalendarEventEffectChecker.eventTitleProbe = { _, _ -> CalendarEventState(true) }
        val out = EffectVerifiers.decorate(
            ctx, "delete_calendar_event", JSONObject("""{"title":"旧会议"}"""),
            "已删除日程「旧会议」（12月17日 15:00）",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("仍查得到"))
    }

    @Test
    fun `update_calendar_event更新后事件消失_纠正模型`() {
        UpdateCalendarEventEffectChecker.eventTitleProbe = { _, _ -> CalendarEventState(false) }
        val out = EffectVerifiers.decorate(
            ctx, "update_calendar_event", JSONObject("""{"title":"团队会议"}"""),
            "已更新日程「团队会议」：现在为 12月18日 10:00 开始",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("查不到"))
    }

    @Test
    fun `第三批9个key全部在ToolRegistry注册表（防漂移）`() {
        val known = ToolRegistry.allToolNames()
        val added = listOf(
            "edit_text_file", "apply_patch", "restore_file", "move_file",
            "zip_files", "unzip_file", "save_summary_txt",
            "delete_calendar_event", "update_calendar_event",
        )
        added.forEach { assertTrue("$it 不在 ToolRegistry 注册表", it in known) }
    }

    // ─────────────── 第四批：脚本/目标/主动开关/任务卡 ───────────────

    @Test
    fun `verifyScriptDeleted_脚本已消失_Verified`() {
        assertTrue(verifyScriptDeleted("Weather", false) is EffectVerification.Verified)
    }

    @Test
    fun `verifyScriptDeleted_脚本仍在_Failed`() {
        assertTrue(verifyScriptDeleted("Weather", true) is EffectVerification.Failed)
    }

    @Test
    fun `verifyScriptDeleted_查询不可用_Unverified`() {
        assertTrue(verifyScriptDeleted("Weather", null) is EffectVerification.Unverified)
    }

    @Test
    fun `verifyGoalSettled_状态一致_Verified`() {
        assertTrue(verifyGoalSettled("减重", "done", "done") is EffectVerification.Verified)
    }

    @Test
    fun `verifyGoalSettled_状态不符_Failed`() {
        val r = verifyGoalSettled("减重", "dropped", "active")
        assertTrue(r is EffectVerification.Failed)
    }

    @Test
    fun `verifyGoalSettled_查不到_Unverified`() {
        assertTrue(verifyGoalSettled("减重", "done", null) is EffectVerification.Unverified)
    }

    @Test
    fun `verifyProactiveToggle_状态一致_Verified`() {
        assertTrue(verifyProactiveToggle("早晚安", true, true) is EffectVerification.Verified)
    }

    @Test
    fun `verifyProactiveToggle_状态不符_Failed`() {
        assertTrue(verifyProactiveToggle("早晚安", true, false) is EffectVerification.Failed)
    }

    @Test
    fun `verifyTaskCleared_任务卡已清空_Verified`() {
        assertTrue(verifyTaskCleared(false) is EffectVerification.Verified)
    }

    @Test
    fun `verifyTaskCleared_任务卡仍在_Failed`() {
        assertTrue(verifyTaskCleared(true) is EffectVerification.Failed)
    }

    @Test
    fun `delete_script删除后仍查到_纠正模型（golden case）`() {
        scriptExistsProbe = { _, _ -> true }
        val out = EffectVerifiers.decorate(
            ctx, "delete_script", JSONObject("""{"name":"Weather"}"""),
            "已删除脚本「Weather」（还剩 3 个脚本），不可恢复。",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("脚本库里仍有"))
    }

    @Test
    fun `update_goal达成后状态仍active_纠正模型`() {
        goalStatusProbe = { _, _ -> "active" }
        val out = EffectVerifiers.decorate(
            ctx, "update_goal", JSONObject("""{"goal_id":"减重","action":"complete"}"""),
            "已达成目标「减重」。为你高兴",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("active"))
    }

    @Test
    fun `update_goal_add_step不核验（不在最小探测范围）`() {
        val raw = "好，已在目标「减重」里加了新的一步：每天走路 30 分钟"
        assertEquals(raw, EffectVerifiers.decorate(ctx, "update_goal", JSONObject(), raw))
    }

    @Test
    fun `manage_proactive开启后开关仍关_纠正模型`() {
        proactiveFeatureProbe = { _, _ -> false }
        val out = EffectVerifiers.decorate(
            ctx, "manage_proactive", JSONObject("""{"action":"toggle","feature":"ritual","on":true}"""),
            "已开启「早晚安」。\n当前主动行为：…",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("开关实际是关"))
    }

    @Test
    fun `manage_proactive查询动作不核验（本就诚实）`() {
        val raw = "当前主动行为：早晚安 已开启 / 日程简报 已关闭"
        assertEquals(raw, EffectVerifiers.decorate(ctx, "manage_proactive", JSONObject("""{"action":"status"}"""), raw))
    }

    @Test
    fun `clear_agent_task清空后任务卡仍在_纠正模型`() {
        taskCardProbe = { true }
        val out = EffectVerifiers.decorate(
            ctx, "clear_agent_task", JSONObject(),
            "好的，已放弃未完成的任务记录。需要重新开始时告诉我要做什么就行",
        )
        assertTrue(out.contains("核验失败"))
        assertTrue(out.contains("任务卡仍在"))
    }

    @Test
    fun `第四批4个key全部在ToolRegistry注册表（防漂移）`() {
        val known = ToolRegistry.allToolNames()
        val added = listOf("delete_script", "update_goal", "manage_proactive", "clear_agent_task")
        added.forEach { assertTrue("$it 不在 ToolRegistry 注册表", it in known) }
    }
}
