package com.rokidlab.phone.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [ToolOutputArchive] 存档写盘契约（3c，2026-12-01）。
 *
 * 逻辑原为 AiConversationService 私有（3b，仅主循环使用），3c 抽共享后子代理两侧出口
 * （结论回传 / 内层工具输出）走同一条存档路径 —— 契约必须对调用方无差别成立：
 * ① 全文逐字节落盘（信息不丢是 3b 以来的底线）；② 超量删最旧（临时层不是永久记录）；
 * ③ 单文件字节上限硬截（防失控输出无限写盘）。
 */
class ToolOutputArchiveTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun checkpoint(fileName: String, fullText: String) =
        ToolOutputCheckpoint.Checkpointed(
            message = "预览（测试桩）",
            fileName = fileName,
            fullText = fullText,
            rawLength = fullText.length,
        )

    @Test
    fun `存档全文逐字节落盘`() {
        val dir = tmp.newFolder("tool_outputs")
        val text = "第一行结论\n中间一大段资料".repeat(50)
        ToolOutputArchive.archive(dir, checkpoint("out-research_subtask-1.txt", text))
        val f = File(dir, "out-research_subtask-1.txt")
        assertTrue(f.exists())
        assertEquals(text, f.readText(Charsets.UTF_8))
    }

    @Test
    fun `目录不存在时自动创建`() {
        // dirFor 返回的目录在首次存档前并不存在（App 冷启动第一次存档路径）
        val dir = File(tmp.root, "files/tool_outputs")
        assertFalse(dir.exists())
        ToolOutputArchive.archive(dir, checkpoint("out-run_shell-1.txt", "content"))
        assertTrue(File(dir, "out-run_shell-1.txt").exists())
    }

    @Test
    fun `超量旧档清理保留最新`() {
        val dir = tmp.newFolder("tool_outputs")
        val max = ToolOutputCheckpoint.MAX_ARCHIVE_FILES
        // 造满 MAX 个旧档（顺序创建 ⇒ lastModified 单调不减；以实际时间戳断言最旧者被清，
        //   不依赖 setLastModified 在具体文件系统上是否生效）
        for (i in 0 until max) {
            File(dir, "old-$i.txt").writeText("old-$i")
        }
        val oldest = dir.listFiles()!!.minByOrNull { it.lastModified() }!!.name
        // 再存一档：恰清掉最旧的一个，总数保持 MAX
        ToolOutputArchive.archive(dir, checkpoint("out-read_text_file-9.txt", "new"))
        val names = dir.listFiles()!!.map { it.name }.toSet()
        assertEquals(max, names.size)
        assertTrue(names.contains("out-read_text_file-9.txt"))
        assertFalse("最旧档应被清掉：$oldest", names.contains(oldest))
        // 清掉的只有这一个：其余 old-* 全部保留
        val survivors = (0 until max).map { "old-$it.txt" }.filter { it != oldest }
        assertEquals(survivors, survivors.filter { it in names })
    }

    @Test
    fun `单文件字节上限硬截`() {
        val dir = tmp.newFolder("tool_outputs")
        val cap = ToolOutputCheckpoint.MAX_ARCHIVE_BYTES
        // 超限全文：前缀可辨识，总字节 > cap
        val text = "HEAD-MARKER-" + "x".repeat((cap * 2).toInt())
        ToolOutputArchive.archive(dir, checkpoint("out-huge-1.txt", text))
        val bytes = File(dir, "out-huge-1.txt").readBytes()
        assertEquals(cap, bytes.size.toLong())
        // 硬截保留开头（报错常在中后段的兜底是头尾预览，存档这份保证开头完整）
        assertTrue(String(bytes.copyOfRange(0, 20), Charsets.UTF_8).startsWith("HEAD-MARKER-"))
    }

    @Test
    fun `dirFor 定位在 filesDir 下同名目录`() {
        val filesDir = tmp.newFolder("files")
        val dir = ToolOutputArchive.dirFor(filesDir)
        assertEquals("tool_outputs", dir.name)
        assertEquals(filesDir, dir.parentFile)
    }
}
