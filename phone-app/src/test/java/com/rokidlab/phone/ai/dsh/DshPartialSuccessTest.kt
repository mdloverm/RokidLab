package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-F：多技能/多 client 包不得用首个成功冒充全部成功。 */
class DshPartialSuccessTest {

    private fun source(anchor: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val direct = File(dir, anchor)
            if (direct.isFile) return direct.readText()
            val nested = File(dir, "phone-app/src/main/$anchor")
            if (nested.isFile) return nested.readText()
            dir = dir.parentFile
        }
        error("cannot locate $anchor")
    }

    @Test
    fun `技能包结果携带成功与失败数量`() {
        val installer = source("java/com/rokidlab/phone/ai/dsh/DshSkillTarballInstaller.kt")
        assertTrue(installer.contains("val installedCount: Int = 1"))
        assertTrue(installer.contains("val failedCount: Int = 0"))
        assertTrue("必须统计全部成功项而不是 firstOrNull", installer.contains("val oks = results.filter { it.success }"))
        assertTrue(installer.contains("InstallResult.Ok(oks.first().skillName!!, oks.first().message, oks.size, failed)"))

        val ui = source("java/com/rokidlab/phone/store/PluginCenterPage.kt")
        assertTrue(ui.contains("R.string.plugin_center_skill_tar_ok_count"))
        assertTrue(ui.contains("R.string.plugin_center_skill_tar_partial"))
    }

    @Test
    fun `侧栏落盘 client 读取同源路径`() {
        val src = source("java/com/rokidlab/phone/ai/dsh/DshSidePanelImporter.kt")
        assertTrue(src.contains("val slotClientPath: String? = null"))
        assertTrue(src.contains("slotClientPath = slotEntry?.path"))
        assertTrue(src.contains("extract.slotClientPath?.let { p -> entries.firstOrNull { it.path == p } }"))
    }
}
