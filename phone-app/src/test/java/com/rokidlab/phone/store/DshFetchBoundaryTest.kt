package com.rokidlab.phone.store

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P2-E：回环代理不得成为 OOM / SSRF 跳板。 */
class DshFetchBoundaryTest {

    private fun source(): String {
        val anchor = "java/com/rokidlab/phone/store/DshPetOverlay.kt"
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
    fun `响应体按上限读取而不是 readBytes`() {
        val src = source()
        // 实现体在 doDshFetch（同步/异步桥共用）；dshFetch 只是委托入口。
        val start = src.indexOf("fun doDshFetch(")
        val end = src.indexOf("\n    }", start)
        assertTrue("找不到 doDshFetch", start >= 0 && end > start)
        val fn = src.substring(start, end)
        assertTrue("不得残留无上限 readBytes", !fn.contains("readBytes()"))
        assertTrue("必须走按上限读取", fn.contains("readCapped(it, MAX_DSH_FETCH_BYTES)"))
        assertTrue("必须有上限常量", src.contains("MAX_DSH_FETCH_BYTES = 32 * 1024 * 1024"))
    }

    @Test
    fun `不跟随重定向且 method 有白名单`() {
        val fn = source().let { src ->
            val start = src.indexOf("fun doDshFetch(")
            src.substring(start, src.indexOf("\n    }", start))
        }
        assertTrue("重定向必须关闭，否则回环白名单可绕过",
            fn.contains("conn.instanceFollowRedirects = false"))
        assertTrue("method 必须有白名单",
            fn.contains("verb !in setOf(\"GET\", \"POST\", \"HEAD\")"))
        assertTrue("host 白名单仍在", fn.contains("host != \"127.0.0.1\" && host != \"localhost\""))
    }
}
