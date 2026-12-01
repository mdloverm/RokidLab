package com.rokidlab.phone.ai.session

import com.rokidlab.phone.R
import java.io.File

/**
 * 单测用的 [SessionText]：直接读 `values/strings.xml`（中文）。
 *
 * ★ 为什么不是手写一份中文映射：会话记录图 / 轨迹的文案已经全部搬进语言包，
 *   手抄映射会在文案改动时静默漂移（测试和真实界面各说一套）。这里直接解析
 *   **真实的**语言包，测试断言的就是用户在中文界面看到的那句话。
 *
 * 语言包用正则读取（不引 javax.xml —— 单测里 android.jar 的桩类可能遮蔽真实实现）。
 */
internal object TestAppRes {

    private val zh: Map<Int, String> by lazy { load() }

    val text: SessionText = SessionText { id, args ->
        val template = zh[id] ?: ""
        if (args.isEmpty()) template else String.format(template, *args)
    }

    private val stringTag = Regex("""<string\s+name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)

    private fun load(): Map<Int, String> {
        val raw = findFile("src/main/res/values/strings.xml").readText()
        val out = HashMap<Int, String>()
        stringTag.findAll(raw).forEach { m ->
            val name = m.groupValues[1]
            val id = runCatching { R.string::class.java.getField(name).getInt(null) }.getOrNull() ?: return@forEach
            out[id] = unescape(m.groupValues[2])
        }
        return out
    }

    private fun unescape(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("\\'", "'")
        .replace("\\\"", "\"")
        .replace("&amp;", "&")

    /** 单测的工作目录可能是模块目录，也可能是仓库根 —— 沿父目录向上找 */
    private fun findFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val f = File(dir, relative)
            if (f.isFile) return f
            dir = dir?.parentFile
        }
        error("cannot locate $relative from ${System.getProperty("user.dir")}")
    }
}
