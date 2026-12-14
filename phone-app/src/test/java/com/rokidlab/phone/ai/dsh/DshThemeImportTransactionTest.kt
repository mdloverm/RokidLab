package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-B：主题导入必须 staging + 全失败点回滚 + 资产失败清单可见。 */
class DshThemeImportTransactionTest {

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
    fun `导入器使用 staging 换入而非直接写最终目录`() {
        val src = source("java/com/rokidlab/phone/ai/dsh/DshThemeImporter.kt")
        assertTrue("必须有 staging 目录", src.contains("\".stage-\""))
        assertTrue("必须有 stage → target 的换入", src.contains("stage.renameTo(target)"))
        assertTrue("换入前必须清理旧目标目录", src.contains("target.deleteRecursively()"))
    }

    @Test
    fun `所有失败出口都回滚本次导入副作用`() {
        val src = source("java/com/rokidlab/phone/ai/dsh/DshThemeImporter.kt")
        // rollback 定义 + 三个失败出口（meta 写失败 / 全 spec 失败 / 异常兜底）
        val rollbackCalls = Regex("""\brollback\(\)""").findAll(src).count()
        assertTrue("rollback 定义 + 至少 3 个失败出口，实际 $rollbackCalls", rollbackCalls >= 4)
        assertTrue("回滚必须删主题", src.contains("ThemeStore.remove(ctx, id)"))
        assertTrue("回滚必须删隐藏壁纸", src.contains("WallpaperStore.remove(ctx, id)"))
        assertTrue("回滚必须删隐藏桌宠皮肤并停宿主", src.contains("DshPetSkinImporter.uninstall(ctx, id)"))
    }

    @Test
    fun `资产级失败带进结果并在 UI 可见`() {
        val importer = source("java/com/rokidlab/phone/ai/dsh/DshThemeImporter.kt")
        assertTrue(importer.contains("val assetFailures: List<String> = emptyList()"))
        assertTrue(importer.contains("assetFailures = assetFailures.toList()"))
        val ui = source("java/com/rokidlab/phone/store/PluginCenterPage.kt")
        assertTrue("UI 必须展示失败清单", ui.contains("R.string.plugin_center_theme_asset_fail"))
    }
}
