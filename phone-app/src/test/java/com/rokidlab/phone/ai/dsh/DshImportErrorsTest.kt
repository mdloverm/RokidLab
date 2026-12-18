package com.rokidlab.phone.ai.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-A：机读错误码必须互斥，不得再靠 contains 猜语义。 */
class DshImportErrorsTest {

    @Test
    fun `已知技术串映射到稳定错误码`() {
        val cases = listOf(
            "no usable image in package" to DshImportErrorCode.NO_IMAGE,
            "no usable wallpaper image" to DshImportErrorCode.NO_WALLPAPER,
            "no recognizable theme variables" to DshImportErrorCode.NO_THEME_VARS,
            "no client.js in package" to DshImportErrorCode.NO_CLIENT,
            "client.js registers no sidebar slot" to DshImportErrorCode.NO_SLOT,
            "no package.json in package" to DshImportErrorCode.NO_MANIFEST,
            "no package.json" to DshImportErrorCode.NO_MANIFEST,
            "no SKILL.md in package" to DshImportErrorCode.NO_SKILL,
            "no resolvable entry in package.json" to DshImportErrorCode.NO_ENTRY,
            "entry missing in package: lib/server.js" to DshImportErrorCode.NO_ENTRY,
            "no host entry in package" to DshImportErrorCode.NO_HOST_ENTRY,
            "host patch file missing in package" to DshImportErrorCode.NO_HOST_ENTRY,
            "host patch has no mount rows" to DshImportErrorCode.NO_HOST_ENTRY,
            "skill pack oversize" to DshImportErrorCode.SKILL_TOO_LARGE,
            "image too large: 99999999" to DshImportErrorCode.TOO_LARGE,
            "HTTP 404" to DshImportErrorCode.NOT_FOUND,
            "budget exceeded" to DshImportErrorCode.TIMEOUT,
            "Unable to resolve host registry.npmjs.org" to DshImportErrorCode.UNREACHABLE,
        )
        cases.forEach { (raw, expected) ->
            assertEquals(raw, expected, DshImportErrors.classify(raw).code)
        }
    }

    @Test
    fun `宽泛子串不得跨类型误命中`() {
        // 旧 contains("entry") 会把入口缺失误判成清单缺失（反之亦然）。
        assertEquals(
            DshImportErrorCode.NO_ENTRY,
            DshImportErrors.classify("no resolvable entry in package.json").code,
        )
        assertEquals(
            DshImportErrorCode.NO_MANIFEST,
            DshImportErrors.classify("no package.json in package").code,
        )
        // 旧 contains("client.js") 会吞掉「有 client.js 但没注册槽位」。
        assertEquals(
            DshImportErrorCode.NO_SLOT,
            DshImportErrors.classify("client.js registers no sidebar slot").code,
        )
        // oversize 与 too large 是两套上限与文案。
        assertEquals(
            DshImportErrorCode.SKILL_TOO_LARGE,
            DshImportErrors.classify("skill pack oversize").code,
        )
        // 字节数/文件名里的 404 不是 HTTP 404。
        assertEquals(
            DshImportErrorCode.TOO_LARGE,
            DshImportErrors.classify("response too large: 40400").code,
        )
        assertEquals(
            DshImportErrorCode.UNKNOWN,
            DshImportErrors.classify("thumb-404.png decode failed").code,
        )
    }

    @Test
    fun `未知与空串落 UNKNOWN 且保留原文`() {
        assertEquals(DshImportErrorCode.UNKNOWN, DshImportErrors.classify(null).code)
        assertEquals(DshImportErrorCode.UNKNOWN, DshImportErrors.classify("  ").code)
        val f = DshImportErrors.classify("  something weird  ")
        assertEquals(DshImportErrorCode.UNKNOWN, f.code)
        assertEquals("something weird", f.detail)
    }

    @Test
    fun `插件中心 UI 不再直接 contains 猜错误语义`() {
        val anchor = "java/com/rokidlab/phone/store/PluginCenterPage.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        val src: String
        while (true) {
            val candidate = File(dir, anchor)
            val nested = File(dir, "phone-app/src/main/$anchor")
            when {
                candidate.isFile -> {
                    src = candidate.readText()
                    break
                }
                nested.isFile -> {
                    src = nested.readText()
                    break
                }
            }
            dir = dir?.parentFile ?: error("cannot locate $anchor")
        }
        assertFalse("导入层不得再 contains 猜语义", src.contains("reason.contains("))
        assertFalse("下载层不得再 contains 猜语义", src.contains("error.contains("))
        assertTrue("导入层必须消费机读错误码", src.contains("DshImportErrors.classify(reason)"))
        assertTrue("下载层必须消费机读错误码", src.contains("DshImportErrors.classify(error)"))
    }
}
