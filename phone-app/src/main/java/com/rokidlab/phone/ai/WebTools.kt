package com.rokidlab.phone.ai

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset

/**
 * 网页「搜索 → 抓取正文 → 请求接口 → 下载文件 → 总结落盘」工具集（AI 联网能力）。
 *
 * 能力分别对应 Agent 工具：
 * - [search]：关键词 → Bing 网页搜索，返回「标题+链接+摘要」候选（供模型挑选最相关的链接）
 * - [fetchPage]：抓取指定网页正文并转为纯文本（供模型总结）
 * - [httpRequest]：任意 method/headers/body 的 HTTP 请求（调第三方开放接口、查 API、提交表单）
 * - [downloadFile]：把一个 URL 的文件**流式**下载到手机下载目录
 * - [saveSummary]：把总结文本写入系统下载目录，并同步导入本地知识库（双写）
 *
 * 注意：本工具集全部由 Agent 工具线程调用（非主线程），可直接执行网络 IO；
 * 结果文本回填给模型后由模型组织最终口语回复。
 *
 * ## 出网准入
 * 四个 URL 入口**都必须先过 [NetGuard]**（公网放行、内网/回环/链路本地一律拒绝，
 * 且重定向逐跳复查）。原因见 [NetGuard] 的类注释：`network_security_config.xml` 出于
 * 真实需要放行了 `127.0.0.1` 与 `192.168.1.168`（眼镜 WebServer），若不拦，
 * "抓个网页"就成了审批闸门的旁路。
 */
object WebTools {
    private const val TAG = "WebTools"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    /** 抓取网页响应体上限（防异常大页面拖垮内存） */
    private const val MAX_BODY_BYTES = 2 * 1024 * 1024

    /** 回填给模型的正文上限字符 */
    private const val MAX_FETCH_TEXT = 16000

    /** 搜索结果最多返回条数 */
    private const val MAX_SEARCH_RESULTS = 6

    /** [httpRequest] 回填给模型的响应体上限字符 */
    private const val MAX_HTTP_TEXT = 8000

    /** [httpRequest] 允许的请求方法（只放常用动词，避免模型造出怪方法） */
    private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")

    /** [downloadFile] 单个文件大小上限：超过即中止，避免一个 URL 塞满用户存储 */
    private const val MAX_DOWNLOAD_BYTES = 200L * 1024 * 1024

    private data class SearchItem(val title: String, val url: String, val snippet: String)

    private data class FetchResult(val title: String, val text: String, val images: List<String> = emptyList())

    /**
     * 抓取时刻的本地时间戳（来源标注用）。
     *
     * 存在的理由：联网结果是**那一刻的快照**，而回答里如果不带时间锚点，
     * 用户就无法判断这个结论今天是否还成立（时效性问题几乎全出在这里）。
     */
    private fun stamp(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date())

    // ═══════════════════════════════════════════════════
    // 搜索
    // ═══════════════════════════════════════════════════

    /**
     * 搜索引擎链（按顺序试，谁先给出结果就用谁）。
     *
     * 为什么必须"多引擎"：单引擎有两个必然后果 ——
     *  1. 它对这个词就是没结果（长尾词、刚发生的事），能力表现为"搜不到"；
     *  2. 它改一次页面结构 / 加一次限流，整条搜索能力就**整体静默失效**，而代码看起来毫无问题。
     *
     * 为什么 Bing RSS 排第一：它返回 XML（约 5KB）而不是 HTML（1~2MB），字段是 `title/link/description`
     * 而不是靠 class 名定位 —— 最不容易被改版打穿，也最省流量。
     * 同引擎的 HTML 解析留作兜底；[SO] 是不同厂商的第二条腿（`data-mdurl` 直接给真实 URL，不必解跳转链）。
     */
    private enum class SearchEngine(val label: String) { BING_RSS("必应"), BING_HTML("必应网页"), SO("360搜索") }

    private fun engineUrl(engine: SearchEngine, q: String): String = when (engine) {
        SearchEngine.BING_RSS -> "https://cn.bing.com/search?q=" + URLEncoder.encode(q, "UTF-8") + "&format=rss&count=10"
        SearchEngine.BING_HTML -> "https://cn.bing.com/search?q=" + URLEncoder.encode(q, "UTF-8") +
            "&count=10&setlang=zh-hans&ensearch=0"
        SearchEngine.SO -> "https://www.so.com/s?q=" + URLEncoder.encode(q, "UTF-8")
    }

    private fun engineHeaders(engine: SearchEngine): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Accept" to if (engine == SearchEngine.BING_RSS) "application/rss+xml,application/xml;q=0.9,*/*;q=0.8"
        else "text/html,application/xhtml+xml,*/*;q=0.8",
    )

    /**
     * 关键词搜索网页（多引擎链式兜底，均无需 Key）。
     * 成功返回候选条目文本并标注**是哪个引擎**给的；全部失败返回说明，模型应如实告知用户。
     *
     * （2026-10-02 摘除）曾有商用搜索 API 头（博查/Tavily），因用户不购 key 整体移除，
     * 回到纯免费引擎链。原实现见 git 历史 / 本日 memory 日志。
     */
    fun search(context: Context, query: String): String {
        val q = query.trim()
        if (q.isEmpty()) return "请提供要搜索的关键词"

        val attempts = mutableListOf<String>()
        for (engine in SearchEngine.values()) {
            val items = try {
                val body = rawGet(engineUrl(engine, q), headers = engineHeaders(engine))
                when (engine) {
                    SearchEngine.BING_RSS -> parseBingRss(body)
                    SearchEngine.BING_HTML -> parseBingResults(body)
                    SearchEngine.SO -> parseSoResults(body)
                }
            } catch (e: Exception) {
                Log.w(TAG, "search on ${engine.label} failed: $q -> ${e.message}")
                attempts += "${engine.label}出错（${e.message}）"
                continue
            }
            if (items.isEmpty()) {
                attempts += "${engine.label}无结果"
                continue
            }
            return items.take(MAX_SEARCH_RESULTS).mapIndexed { i, it ->
                "[${i + 1}] ${it.title}\n    链接：${it.url}\n    摘要：${it.snippet}"
            }.joinToString("\n\n") +
                // 来源标注（方案 §4.3.3b）：搜索结果是**检索那一刻**的快照，模型拿它回答后
                // 用户看到的却是一个没有时间锚点的结论 —— 标明时间，用户才能判断它是否还成立。
                // 一并标注引擎：不同引擎对同一个词的取舍不同，出问题时这是唯一的定位线索。
                "\n\n（以上为${engine.label}搜索结果，抓取时间：${stamp()}）" +
                "\n\n提示：如需深入了解，请对最相关的链接调用 fetch_webpage 读取正文后总结。"
        }
        return "网页搜索没有找到与“$q”相关的结果（已尝试 ${SearchEngine.values().size} 个引擎：" +
            attempts.joinToString("；") + "）。请换个更具体的关键词再试"
    }

    /** 解析 Bing RSS：按 `<item>` 切块，`title/link/description` 都是独立字段，比 HTML 稳定得多 */
    private fun parseBingRss(xml: String): List<SearchItem> {
        val items = mutableListOf<SearchItem>()
        xml.split("<item>").drop(1).forEach { part ->
            if (items.size >= MAX_SEARCH_RESULTS) return@forEach
            val url = Regex("<link>(.*?)</link>", RegexOption.DOT_MATCHES_ALL)
                .find(part)?.groupValues?.get(1)?.trim()?.takeIf { it.startsWith("http") }
                ?: return@forEach
            val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                .find(part)?.groupValues?.get(1)?.let { htmlUnescape(it.trim()) }.orEmpty()
            if (title.isBlank()) return@forEach
            val desc = Regex("<description>(.*?)</description>", RegexOption.DOT_MATCHES_ALL)
                .find(part)?.groupValues?.get(1)?.let { htmlUnescape(it.trim()) }.orEmpty()
            items.add(SearchItem(title, url, desc.replace(Regex("\\s+"), " ").take(150)))
        }
        return items
    }

    /** 解析 360 搜索结果：以 `<li class="res-list"` 切块，`data-mdurl` 就是真实地址（不必解跳转链） */
    private fun parseSoResults(html: String): List<SearchItem> {
        val head = html.indexOf("<li class=\"res-list\"")
        if (head < 0) return emptyList()
        val items = mutableListOf<SearchItem>()
        html.substring(head)
            .split(Regex("(?=<li class=\"res-list\")"))
            .drop(1)
            .forEach { part ->
                if (items.size >= MAX_SEARCH_RESULTS) return@forEach
                val url = Regex("data-mdurl=\"(https?://[^\"]+)\"").find(part)?.groupValues?.get(1)
                    ?: return@forEach
                val title = stripHtml(Regex("<h3[^>]*>([\\s\\S]*?)</h3>").find(part)?.groupValues?.get(1) ?: "")
                    .ifBlank { return@forEach }
                val snippet = Regex("class=\"res-list-summary\"[^>]*>([\\s\\S]*?)</span>").find(part)
                    ?.groupValues?.get(1)?.let { stripHtml(it) }?.ifBlank { null }
                    ?: stripHtml(part).take(120)
                items.add(SearchItem(title, url, snippet.replace(Regex("\\s+"), " ").take(150)))
            }
        return items
    }

    /** 解析 Bing 搜索结果：以 `<li class="b_algo"` 切块，逐块提取 h2>a 链接/标题与首段摘要 */
    private fun parseBingResults(html: String): List<SearchItem> {
        val head = html.indexOf("<li class=\"b_algo\"")
        if (head < 0) return emptyList()
        val items = mutableListOf<SearchItem>()
        html.substring(head)
            .split(Regex("(?=<li class=\"b_algo\")"))
            .drop(1)
            .forEach { part ->
                if (items.size >= MAX_SEARCH_RESULTS) return@forEach
                val url = Regex("<a[^>]+href=\"(https?://[^\"]+)\"").find(part)
                    ?.groupValues?.get(1) ?: return@forEach
                val title = stripHtml(Regex("<h2[^>]*>([\\s\\S]*?)</h2>").find(part)?.groupValues?.get(1) ?: "")
                    .ifBlank { return@forEach }
                val snippet = Regex("<p[^>]*>([\\s\\S]*?)</p>").find(part)?.groupValues?.get(1)
                    ?.let { stripHtml(it) }?.ifBlank { null }
                    ?: stripHtml(part).take(120)
                items.add(SearchItem(title, url, snippet.take(150)))
            }
        return items
    }

    // ═══════════════════════════════════════════════════
    // 抓取正文
    // ═══════════════════════════════════════════════════

    /**
     * 抓取网页正文并转为纯文本。
     * 失败返回以"网页读取失败"开头的说明，模型应如实告知用户。
     */
    fun fetchPage(url: String): String {
        val u = url.trim()
        NetGuard.rejectReason(u)?.let { return "网页读取失败：$it" }
        return try {
            val body = rawGet(
                u,
                headers = mapOf("User-Agent" to UA, "Accept-Language" to "zh-CN,zh;q=0.9"),
            )
            val page = extractPage(body, u)
            val text = page.text.ifBlank { "（未能从该网页提取到正文，可能页面需要登录或使用了脚本渲染）" }
            val truncated = if (text.length > MAX_FETCH_TEXT) {
                text.take(MAX_FETCH_TEXT) + "\n…（正文过长已截断）"
            } else {
                text
            }
            // 候选参考图（2026-10-25）：页面里的图片 URL 一并列出，「搜设计参考 → 读页面 →
            // 拿图」这条链的最后一环。没有就整块不出现。
            val imgBlock = if (page.images.isEmpty()) "" else
                "\n\n页面图片（候选参考图 URL，最多 8 张；需要看图/取图时用这些地址）：\n" +
                    page.images.mapIndexed { i, iu -> "${i + 1}. $iu" }.joinToString("\n")
            buildString {
                // 来源标注（方案 §4.3.3b）：只给正文而不给 URL，模型就**无法**在回答里注明出处，
                // 用户也就无从核对 —— "看起来像真的"和"可被核对"的差别全在这一行。
                append("来源：").append(u).append('\n')
                append("抓取时间：").append(stamp()).append('\n')
                append("网页标题：").append(page.title.ifBlank { "（无标题）" }).append("\n\n")
                append(truncated)
                append(imgBlock)
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetch failed: $u -> ${e.message}")
            "网页读取失败（${e.message}），请确认链接可正常访问后重试"
        }
    }

    /** 提取正文：去脚本/样式/导航等噪音块 → 剥离标签 → 解码实体 → 压缩空白 */
    private fun extractPage(html: String, baseUrl: String?): FetchResult {
        val title = stripHtml(
            Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1) ?: "",
        )
        var text = html
        text = Regex("(?is)<(script|style|noscript|svg|iframe|nav|footer|header|form)[^>]*>.*?</\\1>")
            .replace(text, " ")
        text = text.replace(Regex("(?is)<!--.*?-->"), " ")
        text = stripHtml(text)
        return FetchResult(title, text, extractImageUrls(html, baseUrl))
    }

    /**
     * 从 HTML 提取候选图片 URL（2026-10-25，「搜设计参考」链路的最后一环）。
     *
     * 为什么需要：fetch_webpage 原先剥掉所有标签，模型永远拿不到页面里的图 ——
     * 「search_web 找参考 → fetch_webpage 读页面 → 拿图」这条链在最后一环断开
     * （用户实测「需要查看图片设计时不主动」的能力根因之一）。
     *
     * 规则：http/https 直链优先；懒加载属性优先于 src（data-src/data-original 里才是真图，
     * src 常是占位灰条/1px）；都没有再退 srcset 首个候选；相对地址基于 [baseUrl] 解析
     * （//host 补协议、/path 补 host，其余不猜）；data: 内联图与宽高 ≤2px 的跟踪像素
     * 跳过；去重，最多 [limit] 张。
     */
    internal fun extractImageUrls(html: String, baseUrl: String? = null, limit: Int = 8): List<String> {
        val out = LinkedHashSet<String>()
        Regex("(?is)<img\\b[^>]*>").findAll(html).forEach { m ->
            if (out.size >= limit) return@forEach
            val tag = m.value
            // 1px 跟踪像素 / spacer：宽或高 ≤2 即跳过
            val w = Regex("(?i)\\bwidth\\s*=\\s*[\"']?(\\d+)").find(tag)?.groupValues?.get(1)?.toIntOrNull()
            val h = Regex("(?i)\\bheight\\s*=\\s*[\"']?(\\d+)").find(tag)?.groupValues?.get(1)?.toIntOrNull()
            if ((w != null && w <= 2) || (h != null && h <= 2)) return@forEach
            // ⚠️ 属性名用负向回顾挡连字符：`\bsrc` 会命中 `data-src=` 的尾巴。
            // ⚠️ 懒加载属性优先：src 在懒加载站点上只是占位，data-src/data-original 才是真图。
            val raw = listOf("data-src", "data-original", "src").firstNotNullOfOrNull { attr ->
                Regex("(?i)(?<![-\\w])$attr\\s*=\\s*[\"']([^\"']+)[\"']").find(tag)?.groupValues?.get(1)
            } ?: Regex("(?i)(?<![-\\w])srcset\\s*=\\s*[\"']([^\"']+)[\"']").find(tag)?.groupValues?.get(1)
                ?.split(',')?.firstOrNull()?.trim()?.substringBefore(' ')
                ?: return@forEach
            val url = resolveImgUrl(raw.trim(), baseUrl) ?: return@forEach
            if (url.startsWith("https://") || url.startsWith("http://")) out.add(url)
        }
        return out.toList()
    }

    /** 相对图片地址解析：只解 //host 与 /path 两种确定形态，其余（../ 等）不猜 */
    private fun resolveImgUrl(raw: String, baseUrl: String?): String? {
        if (raw.isEmpty()) return null
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        if (raw.startsWith("//")) return "https:$raw"
        if (raw.startsWith("/") && baseUrl != null) {
            val scheme = if (baseUrl.startsWith("https://", ignoreCase = true)) "https://" else "http://"
            val host = baseUrl.substringAfter("://").substringBefore('/')
            if (host.isEmpty()) return null
            return scheme + host + raw
        }
        return null
    }

    // ═══════════════════════════════════════════════════
    // 任意 HTTP 请求（调接口）
    // ═══════════════════════════════════════════════════

    /**
     * 发起一次 HTTP 请求（任意 method / headers / body），返回「状态行 + 关键响应头 + 响应体」文本。
     *
     * 与 [fetchPage] 的分工：fetchPage 面向「读网页」，本方法面向「调接口」——
     * GET 查开放 API、POST 提交 JSON/表单、PUT/DELETE 都要能用。
     *
     * ★ 非 2xx **不抛异常**：状态码与响应体一并回填给模型，由它判断是参数写错了、
     *   还是权限/额度问题（只回一句"请求失败"会让模型无从修正，只能瞎猜重试）。
     */
    fun httpRequest(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String? = null,
    ): String {
        val m = method.trim().uppercase().ifEmpty { "GET" }
        if (m !in ALLOWED_METHODS) {
            return "请求失败：不支持的 method「$m」，只支持 ${ALLOWED_METHODS.joinToString("/")}"
        }
        val u = url.trim()
        NetGuard.rejectReason(u)?.let { return "请求失败：$it" }
        return try {
            val hdrs = LinkedHashMap<String, String>()
            headers.forEach { (k, v) -> hdrs[k] = v }
            if (hdrs.keys.none { it.equals("User-Agent", ignoreCase = true) }) hdrs["User-Agent"] = UA
            if (hdrs.keys.none { it.equals("Accept-Language", ignoreCase = true) }) {
                hdrs["Accept-Language"] = "zh-CN,zh;q=0.9"
            }
            // 出网准入 + 逐跳重定向复查都在 NetGuard 里；连接归调用方 disconnect
            val conn = NetGuard.open(u, m, hdrs, connectTimeoutMs = 10_000, readTimeoutMs = 20_000)
            try {
                val payload = body?.takeIf { it.isNotEmpty() && m != "GET" && m != "HEAD" }
                    ?.toByteArray(Charsets.UTF_8)
                if (payload != null) {
                    conn.doOutput = true
                    val ct = contentType?.trim().takeUnless { it.isNullOrEmpty() }
                        ?: "application/json; charset=utf-8"
                    if (conn.getRequestProperty("Content-Type") == null) {
                        conn.setRequestProperty("Content-Type", ct)
                    }
                    conn.outputStream.use { it.write(payload) }
                }
                val code = conn.responseCode
                // 4xx/5xx 的说明在 errorStream 里；某些服务端两个都为空，按空响应体处理
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val bytes = stream?.use { readLimited(it) } ?: ByteArray(0)
                val cs = runCatching {
                    Charset.forName(detectCharset(conn.getHeaderField("Content-Type"), bytes))
                }.getOrDefault(Charsets.UTF_8)
                val text = String(bytes, cs)
                buildString {
                    append("HTTP ").append(code).append('\n')
                    headerSummary(conn).forEach { append(it).append('\n') }
                    if (m == "HEAD") {
                        append("（HEAD 请求，无响应体，文件大小见 Content-Length）")
                    } else if (text.isBlank()) {
                        append("（响应体为空）")
                    } else {
                        append("响应体（").append(text.length).append(" 字符）：\n")
                        append(if (text.length > MAX_HTTP_TEXT) text.take(MAX_HTTP_TEXT) + "\n…（响应过长已截断）" else text)
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.e(TAG, "http request failed: $m $u -> ${e.message}")
            "请求失败（${e.message}）。请确认链接可达、参数正确；若提示明文流量被拒，请改用 https。"
        }
    }

    /**
     * 响应头摘要：只回**对调接口有用**的几行。
     *
     * 过滤 `Set-Cookie`（可能很长且含会话凭据，回填给模型既无用又平白增加泄露面），
     * 单行超 200 字符截断，总量限 12 条 —— 否则一个普通响应就能吃掉大半上下文。
     */
    private fun headerSummary(conn: HttpURLConnection): List<String> = runCatching {
        conn.headerFields.entries
            .filter { it.key != null && !it.key.equals("Set-Cookie", ignoreCase = true) }
            .take(12)
            .map { (k, vs) ->
                val v = vs.firstOrNull().orEmpty().replace(Regex("\\s+"), " ").take(200)
                "$k: $v"
            }
    }.getOrDefault(emptyList())

    // ═══════════════════════════════════════════════════
    // 下载文件
    // ═══════════════════════════════════════════════════

    /**
     * 把一个 URL 的文件流式下载到手机下载目录（`Download[/folder]/<fileName>`）。
     *
     * 三条设计约束：
     *  - **流式**：边读边写，不把整个文件读进内存（APK/压缩包动辄几十 MB，"先读字节再落盘"会 OOM）；
     *  - **有上限**：超过 [MAX_DOWNLOAD_BYTES] 直接中止（服务端给了 Content-Length 就先判，
     *    没给则在写入过程中判），避免一个 URL 把用户存储写满；
     *  - **失败即清理**：中断/超限时删掉半成品（MediaStore 的 pending 行也要删），
     *    不让用户在下载目录里看到一个打不开的残缺文件。
     *
     * @return 给模型的结果文本：成功以「已下载」开头（含大小与位置），失败以「下载失败」开头
     */
    fun downloadFile(context: Context, url: String, fileName: String, folder: String): String {
        val u = url.trim()
        NetGuard.rejectReason(u)?.let { return "下载失败：$it" }
        val name = sanitizeFileName(fileName.ifBlank { fileNameFromUrl(u) })
        if (name.isBlank()) return "下载失败：无法从链接推断文件名，请用 fileName 参数指定"
        val sub = folder.trim().replace('\\', '/').trim('/')
        if (sub.isNotEmpty() && sub.split('/').any { !it.matches(Regex("[\\w\\-\\u4e00-\\u9fa5]{1,40}")) }) {
            return "下载失败：folder 不合法（$folder），只允许中英文/数字/下划线/连字符构成的目录名"
        }
        val relPath = listOf(Environment.DIRECTORY_DOWNLOADS, sub).filter { it.isNotEmpty() }.joinToString("/")
        Log.i(TAG, "downloadFile: $u -> $relPath/$name")

        var conn: HttpURLConnection? = null
        var uri: Uri? = null
        var legacy: File? = null
        return try {
            conn = NetGuard.open(
                u,
                "GET",
                mapOf("User-Agent" to UA),
                connectTimeoutMs = 15_000,
                readTimeoutMs = 30_000,
            )
            val code = conn.responseCode
            if (code !in 200..299) return "下载失败：服务器返回 HTTP $code（${conn.responseMessage}）"
            val total = conn.contentLengthLong
            if (total > MAX_DOWNLOAD_BYTES) {
                return "下载失败：文件太大（${humanSize(total)}），超过 ${MAX_DOWNLOAD_BYTES / 1024 / 1024}MB 上限"
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // 覆盖式下载：同目录同名先删，避免 MediaStore 自动改名堆出 (1)(2)(3)
                context.contentResolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf("$relPath/", name),
                )
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(name))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "下载失败：无法在下载目录创建文件"
            }

            var received = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { ins ->
                val os = if (uri != null) {
                    context.contentResolver.openOutputStream(uri!!) ?: throw IOException("无法写入文件")
                } else {
                    val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                    legacy = File(base, if (sub.isEmpty()) name else "$sub/$name").apply { parentFile?.mkdirs() }
                    FileOutputStream(legacy!!)
                }
                os.use { out ->
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        received += n
                        if (received > MAX_DOWNLOAD_BYTES) {
                            throw IOException("文件超过 ${MAX_DOWNLOAD_BYTES / 1024 / 1024}MB 上限，已中止")
                        }
                    }
                    out.flush()
                }
            }
            uri?.let {
                context.contentResolver.update(
                    it,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            }
            Log.i(TAG, "downloadFile ok: $relPath/$name ($received bytes)")
            return "已下载 $name（${humanSize(received)}）到「手机存储/$relPath/」。" +
                "需要看内容/解压/读取时，用 list_files(scope=\"downloads\") 或 read_text_file 定位它。"
        } catch (e: Exception) {
            // 失败必须清理半成品（否则用户看到的是一个打不开的残缺文件）
            runCatching { uri?.let { context.contentResolver.delete(it, null, null) } }
            runCatching { legacy?.delete() }
            Log.e(TAG, "downloadFile failed: $u -> ${e.message}")
            "下载失败（${e.message}）。请确认链接可直接访问（有些地址需要登录或带鉴权头）后重试。"
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 文件名清洗：去路径分隔符与非法字符，超长时保住扩展名 */
    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_").trim().trim('.')
        if (cleaned.isEmpty()) return ""
        if (cleaned.length <= 80) return cleaned
        val dot = cleaned.lastIndexOf('.')
        val ext = if (dot > 0 && cleaned.length - dot <= 8) cleaned.substring(dot) else ""
        return cleaned.take(80 - ext.length) + ext
    }

    /** 从链接末段推断文件名（去掉 query/fragment 并做 URL 解码） */
    private fun fileNameFromUrl(url: String): String {
        val path = url.substringBefore('#').substringBefore('?')
        val last = path.trimEnd('/').substringAfterLast('/')
        return runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
    }

    /** 字节数转人类可读（回填给模型，让它能直接念给用户听） */
    private fun humanSize(bytes: Long): String {
        val b = bytes.coerceAtLeast(0)
        return when {
            b >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f GB", b / 1073741824.0)
            b >= 1024L * 1024 -> String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0)
            b >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    // ═══════════════════════════════════════════════════
    // 保存总结（下载目录 + 知识库双写）
    // ═══════════════════════════════════════════════════

    /**
     * 将总结文本保存为 txt：写入系统下载目录（API29+ 走 MediaStore.Downloads），
     * 并导入本地知识库，返回给模型的结果文本（含文件位置与后续可追问提示）。
     */
    fun saveSummary(context: Context, title: String, content: String): String {
        val t = title.trim().ifBlank { "网页总结" }
        val body = content.trim()
        if (body.isEmpty()) return "没有可保存的总结内容，请先完成总结再调用本工具"
        val saved = try {
            writeToDownloads(context, t, body)
        } catch (e: Exception) {
            Log.e(TAG, "save txt failed: ${e.message}")
            return "保存 txt 文件失败（${e.message}），请稍后重试"
        }
        // ★ 产物回报（2026-10-13 审计修）：产物在下载目录，路径不出现在参数里
        //   （文件名由 title 经 sanitize 得来）⇒ ARTIFACT_SPECS 推不出来，由这里回报真实路径。
        ProducedFileSink.record(saved.absolutePath, saved.displayName)
        // 同步导入知识库，之后可被 search_knowledge_base 检索
        val kbOk = runCatching { KnowledgeBase.importText(context, "网页总结：$t", body) }.isSuccess
        Log.i(TAG, "saveSummary ok: file=${saved.absolutePath} kb=$kbOk")
        return if (kbOk) {
            "总结已保存为 txt 文件：${saved.displayName}（位于系统下载目录），并已存入知识库，之后可随时问我“$t”的相关内容"
        } else {
            "总结已保存为 txt 文件：${saved.displayName}（位于系统下载目录），但知识库导入失败"
        }
    }

    /** 下载目录写入结果（2026-10-13）：展示名给用户/模型看，绝对路径供产物芯片点开预览 */
    private data class DownloadFile(val displayName: String, val absolutePath: String)

    /** 写入下载目录（API29+ MediaStore；低版本退化为应用专属目录，免存储权限） */
    private fun writeToDownloads(context: Context, title: String, text: String): DownloadFile {
        val safeTitle = title.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), " ")
            .trim().take(60).ifBlank { "网页总结" }
        val fileName = "$safeTitle.txt"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver
                .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法在下载目录创建文件")
            context.contentResolver.openOutputStream(uri)?.use { os ->
                os.write(text.toByteArray(Charsets.UTF_8))
            } ?: throw IOException("无法写入文件内容")
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            // 公共下载目录绝对路径（唯一产地 FileWorkspace.downloadAbsPath，与落盘位置一一对应）
            return DownloadFile(fileName, FileWorkspace.downloadAbsPath(context, fileName))
        }
        // API < 29：写入应用专属下载目录（无需存储权限）
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val file = File(dir, fileName)
        writeTextFileAtomically(file, text)
        return DownloadFile(fileName, file.absolutePath)
    }

    /**
     * 把 AI 生成的单个代码/项目文件写入「下载目录/<项目名>/…」（Agent 的 save_code_file 工具）。
     *
     * API29+ 走 MediaStore.Downloads：RELATIVE_PATH 支持多级子目录（Download/<project>/<dir>），
     * 文件管理器可见；低版本退化为应用专属目录（免存储权限）。同名文件先删后写，支持覆盖式重复生成。
     * 一次只写一个文件；多文件项目由模型按文件逐个调用。
     *
     * @return 给模型的结果文本：成功以「已生成」开头（含项目路径），失败以「保存失败」开头
     */
    fun writeProjectFile(context: Context, project: String, filePath: String, content: String): String {
        val rawProj = project.trim()
        if (rawProj.isBlank()) return "保存失败：项目名不能为空"
        // 名字解析（2026-10-10 用户反馈："让它改 AIUI 项目总说找不到"）：
        //  · 名字本身就合法（`aiui-demo`）⇒ 一律当成**新项目的文件夹名**，绝不做模糊匹配 ——
        //    否则新建 "html" 会被匹配到已有的 "html-test"，写到别人的项目里；
        //  · 名字不合法（带空格/括号，如「AIUI 自检 (aiui-selftest)」）⇒ 模型显然是在用**应用名**
        //    指代已有项目，解析成真实文件夹名，避免"改已有项目"变成"新建一个怪名字的项目"。
        val proj = if (rawProj.matches(Regex("[\\w\\-\\u4e00-\\u9fa5]{1,40}"))) {
            rawProj
        } else {
            AiuiProject.resolveProjectName(context, rawProj)
                ?: return "保存失败：项目名不合法（仅限中英文、数字、下划线、连字符，最长 40 个字符）。" +
                    FileWorkspace.availableProjectsHint(context)
        }
        val rel = filePath.trim().replace('\\', '/').trim('/')
        if (rel.isBlank()) return "保存失败：文件路径不能为空"
        val segments = rel.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) {
            return "保存失败：文件路径不合法（$rel）"
        }
        val segOk = Regex("^[\\w\\-\\u4e00-\\u9fa5][\\w.\\- \\u4e00-\\u9fa5]{0,80}$")
        if (segments.any { !it.matches(segOk) }) {
            return "保存失败：文件名含非法字符或超长（最长 81 字符）"
        }
        if (content.length > 200_000) {
            return "保存失败：单文件内容过大（${content.length} 字符 > 20 万），请拆小后分次生成"
        }
        val fileName = segments.last()
        val subDir = segments.dropLast(1)
        // 剥离「读回执抬头」（与 edit_text_file 同一道闸）：模型把 read_text_file 的返回
        // 连抬头一起抄进源码是高频事故（2026-12-07 写坏 aiui today-news/index.ink）。
        // 放在所有 content 校验/落盘之前，保证校验与产物看到的是同一份正文。
        val (payload, strippedEcho) = FileWorkspace.stripReadReceiptEcho(content, fileName)
        Log.i(TAG, "writeProjectFile: project=$proj file=$rel chars=${payload.length}")
        // ★ AIUI 项目 pages/ 目录硬拦截（2026-12-06 修 5 项目 4 个退化成 HTML 的根因）：
        //   模型明知 AIUI 要 .ink 格式，但有时会偷懒把页面写成 .html/.vue/.jsx 直接绕过
        //   下面的 validateInkContent 后缀校验（只对 .ink 触发）。检测逻辑：
        //   - 项目已存在 app.json → 确定是 AIUI 项目；
        //   - 写入路径在 pages/ 子目录下 → 确定是 AIUI 页面位置；
        //   - 文件后缀不是 .ink → 直接拒绝落盘，让模型当场改后缀 + 用 .ink SFC 格式。
        val isAiuiProject = runCatching {
            val src = context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                ?.listFiles()?.firstOrNull { it.isDirectory && it.name == proj }
            src?.let { java.io.File(it, "app.json").isFile } == true
        }.getOrDefault(false)
        val inPagesDir = subDir.isNotEmpty() && subDir.firstOrNull() == "pages"
        val inkRequiredSuffixes = setOf(".html", ".htm", ".vue", ".jsx", ".tsx")
        if (isAiuiProject && inPagesDir && fileName.substringAfterLast('.', "").lowercase() in inkRequiredSuffixes) {
            val hint = AiuiProject.validateInkContent(payload)
            Log.w(TAG, "writeProjectFile: aiui pages/*.html rejected: $proj/$rel")
            return "保存失败：AIUI 项目的 pages/ 目录下**禁止写 HTML/Vue 文件**（眼镜引擎解析不了，会黑屏）。请改成 .ink 后缀并用 AIUI SFC 四块结构：<script def> + <script setup> + <page> + <style>" +
                (hint?.let { "（额外提示：$it）" } ?: "")
        }
        // AIUI 页面（.ink）强制符合 SFC 规范：渲染引擎只认 <page> 作模板根，
        // 若写成 <template> 的 Vue 风格会被判为不合规直接拒绝落盘，模型收到
        // 错误提示后会在工具循环里按规范重写 → 保证源文件从写入起就合规（防黑屏）。
        if (fileName.endsWith(".ink", ignoreCase = true)) {
            AiuiProject.validateInkContent(payload)?.let { err ->
                Log.w(TAG, "writeProjectFile: ink rejected: $proj/$rel -> $err")
                return "保存失败：$proj/$rel 不符合 AIUI 页面规范：$err"
            }
        }
        // 宿主未配置 API 拦截（.ink 页面与 agent-worker .js 都可能调 navigator.*）：
        // 官方技能文档可能超前于本端 runtime，落盘前静态扫描直接拒绝 + 给改法，
        // 模型在工具循环里自动重写（详见 AiuiProject.validateHostCapabilities 注释）。
        if (fileName.endsWith(".ink", ignoreCase = true) || fileName.endsWith(".js", ignoreCase = true)) {
            AiuiProject.validateHostCapabilities(payload)?.let { err ->
                Log.w(TAG, "writeProjectFile: host-api rejected: $proj/$rel")
                return "保存失败：$proj/$rel $err"
            }
        }
        // 工程源码真相（Lab 共享盘 aiui_projects/<project>/）：build_aiui_app 打包 .aix、
        // 文件工具、容器内 run_shell（/mnt/lab/aiui_projects/…）读写的都是这一份。
        // ★ 2026-10-17 审计修：镜像写失败**必须如实上报**，不能再 runCatching 空吞 ——
        //   旧代码镜像写失败时工具照样回「已生成」，模型以为落盘成功就继续下一步，
        //   等用户要 build_aiui_app 打包时才发现工程镜像缺文件，且从结果文本反推不出
        //   「写入那一瞬间就失败了」。公开副本与源码是两份存储，公开写成功 ≠ 源码写成功。
        //   处理方式：不判整体失败（公开副本可能已落成），在成功文案里追加显式警告，
        //   让模型告知用户「打包会用不到这个文件」，并建议重试一次。
        val mirrorErr = runCatching {
            val mirror = File(AiuiProject.projectsRoot(context), "$proj/$rel").apply { parentFile?.mkdirs() }
            writeTextFileAtomically(mirror, payload)
        }.exceptionOrNull()?.message
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = (listOf(Environment.DIRECTORY_DOWNLOADS, proj) + subDir).joinToString("/")
            // 覆盖式生成：先清掉同路径同名旧文件，避免 MediaStore 自动改名堆积重复文件
            context.contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf("$relPath/", fileName),
            )
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(fileName))
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "保存失败：无法在下载目录创建文件"
            context.contentResolver.openOutputStream(uri)?.use { os ->
                os.write(payload.toByteArray(Charsets.UTF_8))
            } ?: return "保存失败：无法写入文件内容"
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            // ★ 旧副本提示（2026-10-12 真机缺口）：重写任务换了个项目名落盘时，
            //   旧项目里的同名文件仍是旧版——真机实例（贪吃蛇）：新版写到 snake-game/，
            //   白屏旧版还躺在 Lab/snake-game/，用户点开旧的就是白屏。这里把同名旧副本
            //   扫出来塞进工具结果，让模型在最终回复里如实告知（模型可自行选择清理）。
            val stale = findStaleCopies(context, proj, fileName)
            return "已生成 $proj/$rel（${payload.length} 字符）。项目目录：手机存储/Download/$proj/$stale" +
                mirrorWarning(mirrorErr) + stripEchoWarning(strippedEcho)
        }
        // API < 29：写入应用专属目录兜底（内容完整，路径对用户不可见）
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val file = File(base, "$proj/$rel").apply { parentFile?.mkdirs() }
        writeTextFileAtomically(file, payload)
        return "已生成 $proj/$rel（${payload.length} 字符）。项目目录：$file" +
            mirrorWarning(mirrorErr) + stripEchoWarning(strippedEcho)
    }

    /**
     * 「已剥离读回执抬头」的提示尾串。剥了必须说出来：否则模型以为抬头也落了盘，
     * 下次还会把 `read_text_file` 的返回整段抄进源码。
     */
    private fun stripEchoWarning(stripped: Boolean): String =
        if (!stripped) "" else
            "\n⚠️ 已自动剥离首行的「读回执抬头」（形如「路径」完整内容（N 字符）：）——" +
                "那是 read_text_file 的返回格式，不属于文件内容，下次写入请只写正文。"

    /**
     * 镜像写失败的警告尾串（2026-10-17 审计修）：成功文案必须如实告知工程镜像没落上，
     * 否则模型会继续按"文件已就位"推进（build_aiui_app 打包时才发现缺文件）。
     * 措辞指向**后果**（打包读不到）而不是存储细节，模型能转述、能决定重试。
     */
    private fun mirrorWarning(err: String?): String =
        if (err == null) "" else
            "\n⚠️ 工程镜像写入失败（$err）：本文件只落到了下载目录，" +
                "打包 AIUI 应用（build_aiui_app）时会读不到它。建议重试保存一次；" +
                "若再次失败，请在回复里如实告知用户该文件无法参与打包。"

    /**
     * 扫描「下载目录/其它项目/」里与本文件**同名**的旧副本（[writeProjectFile] 落盘成功后调用）。
     *
     * 只查 [MediaStore.Downloads]：writeProjectFile 的产物都经 MediaStore 写入（应用自有贡献，
     * 无需读存储权限即可查回）；用户手动放进来的同名文件同样能查到，属正当提示范围。
     * 返回拼好的提示尾串（无旧副本时为空串）；任何查询异常静默吞掉——这是**附加信息**，
     * 不值得为它让保存失败。
     */
    private fun findStaleCopies(context: Context, proj: String, fileName: String): String {
        return runCatching {
            val rootPrefix = "${Environment.DIRECTORY_DOWNLOADS}/"
            val projPrefix = "$rootPrefix$proj/"
            val found = mutableListOf<String>()
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(fileName, "$rootPrefix%"),
                null,
            )?.use { c ->
                while (c.moveToNext() && found.size < 3) {
                    val p = c.getString(0) ?: continue
                    // 本项目自己（覆盖更新）与非 Download 前缀（理论不会有）跳过
                    if (p == projPrefix || !p.startsWith(rootPrefix)) continue
                    found.add(p.removePrefix(rootPrefix).trimEnd('/') + "/" + fileName)
                }
            }
            if (found.isEmpty()) ""
            else "；注意：下载目录其它项目里存在同名旧副本（本次未改动）：" + found.joinToString("、")
        }.getOrDefault("")
    }

    /**
     * 删除「下载目录/<项目名>/」下的全部生成文件（[writeProjectFile] 落盘的公开副本）。
     *
     * **为什么必须删这里**：生成的源文件同时存在两处 —— 公开的 `Download/<项目名>/`
     * （MediaStore，用户在文件管理器里能看到，AI 回复里报的也是这个路径）与 Lab 共享盘的
     * 工程源码 `aiui_projects/<项目名>/`（打包 .aix 时读它，容器内即 /mnt/lab/aiui_projects/…）。
     * 管理页删除项目时只删了
     * 源码目录，于是用户看到「项目删了，手机上的源文件目录还在」。
     *
     * API29+ 走 MediaStore：先查 RELATIVE_PATH 前缀匹配的行，再按 _ID 逐条删除 ——
     * 用 id 而不是 LIKE 通配，避免项目名里的 `_` / `%` 被当成 LIKE 通配符误伤。
     * 低版本退化为删除应用专属下载目录（免存储权限）。
     *
     * @return 实际删除的文件数（仅用于日志）
     */
    fun deleteDownloadedProject(context: Context, project: String): Int {
        val proj = project.trim()
        if (proj.isBlank()) return 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val prefix = "${Environment.DIRECTORY_DOWNLOADS}/$proj/"
            val uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val ids = mutableListOf<Long>()
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH),
                    null,
                    null,
                    null,
                )?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val relCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                    while (c.moveToNext()) {
                        val rel = c.getString(relCol) ?: continue
                        if (rel.startsWith(prefix)) ids.add(c.getLong(idCol))
                    }
                }
            }.onFailure { Log.w(TAG, "deleteDownloadedProject: query failed for $proj: ${it.message}") }
            var deleted = 0
            ids.forEach { id ->
                runCatching {
                    if (context.contentResolver.delete(ContentUris.withAppendedId(uri, id), null, null) > 0) {
                        deleted++
                    }
                }
            }
            Log.i(TAG, "deleteDownloadedProject: $proj -> deleted $deleted/${ids.size} files under Download/$proj/")
            // MediaStore 只删文件行，**不动磁盘上的目录**——删完后 Download/<proj>/ 的空目录
            // 会一直留在文件管理器里（用户报"一堆空目录残留"的直接来源之一）。
            // 自底向上修剪空目录；目录非空（还有非本次删除范围的东西）或无权删除时自然停下。
            pruneEmptyDirs(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), proj))
            return deleted
        }
        // API < 29：writeProjectFile 的兜底路径写在应用专属下载目录，直接整目录删
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, proj)
        val ok = runCatching { dir.deleteRecursively() }.getOrDefault(false)
        Log.i(TAG, "deleteDownloadedProject(legacy): $proj -> removed=$ok")
        return if (ok) 1 else 0
    }

    /**
     * 自底向上修剪 [root] 目录树里的**空目录**（含 [root] 本身）。
     * 只删确认已空的目录（delete() 对非空目录本来就返回 false，天然安全）；
     * 授予「所有文件访问」时能真删，未授权时静默失败（空目录残留，无害）。
     */
    private fun pruneEmptyDirs(root: File?) {
        if (root == null || !root.isDirectory) return
        runCatching {
            root.walkBottomUp().filter { it.isDirectory }.forEach { d ->
                d.list()?.isEmpty() == true && d.delete()
            }
        }
    }

    /**
     * 读取 AI 生成项目（Lab 共享盘 aiui_projects/<project>/）里的源码，供模型修改
     * 已有代码时参考（read_code_file 工具）。只读不改任何文件。
     * filePath 为空时返回整个项目的文件清单；带 filePath 时返回该文件完整内容。
     *
     * @return 给模型的结果文本：成功以「项目」描述开头，失败以「读取失败」开头
     */
    fun readProjectFile(context: Context, project: String, filePath: String): String {
        val asked = project.trim()
        if (asked.isBlank()) return "读取失败：项目名不能为空"
        // 名字归一（2026-10-10 用户反馈："让它改 AIUI 项目总说找不到"）：
        // 用户/模型可能用**应用名/显示名**（如「AIUI 自检 (aiui-selftest)」）指代项目，
        // 而目录名是**文件夹名**（`aiui-selftest`）—— 不解析就一律"项目不存在"。
        val proj = AiuiProject.resolveProjectName(context, asked)
            ?: return "项目“$asked”不存在。${FileWorkspace.availableProjectsHint(context)}" +
                "它也可能只是本地上传的 .aix（那种没有可编辑的工程源码）。"
        val dir = AiuiProject.projectDir(context, proj)
        if (!dir.isDirectory) {
            return "项目“$proj”还没有可读取的源码：若它是之前对话生成的，请先确认项目名（可让我查“我的 AI 应用”），或先用“保存代码文件”工具生成；若它只是本地上传的 .aix，则没有可编辑的工程源码。"
        }
        val sources = dir.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".") }
            .sortedBy { it.relativeTo(dir).path }
            .toList()
        if (sources.isEmpty()) return "项目“$proj”目录里还没有任何源码文件"

        val rel = filePath.trim().replace('\\', '/').trim('/')
        if (rel.isEmpty()) {
            val lines = sources.map { f ->
                val p = f.relativeTo(dir).path.replace('\\', '/')
                "- $p（${f.readText(Charsets.UTF_8).length} 字符）"
            }
            return "项目“$proj”现有 ${sources.size} 个源码文件：\n" + lines.joinToString("\n") +
                "\n需要读取某个文件的完整内容时，把 file 参数设为上面的相对路径即可。" +
                // ★ 2026-10-09（P2-13）：本工具"只传 project 也列清单"原是有意设计（改代码前先看有哪些
                // 文件），但真机上模型因此形成了**错误语义**——以为「read_code_file 就是列目录的」，
                // 于是反复用它列清单（gps-live 案 3 次），甚至去 read 一个根本不存在的 index.html。
                // 修法**不是删掉这个能力**（那会破坏"改代码前先勘察"的正常流程），
                // 而是在返回里**明确指路**：列目录/找文件有专门的工具，本工具的职责是"读源码"。
                "\n⚠️ 只是**浏览/查找**文件（不读内容）时，请改用 list_files / search_files，" +
                "本工具只负责读取你已确定要看的那个文件的源码。"
        }
        // 相对路径合法性校验（与写文件同规则），防止逃出项目目录
        val segments = rel.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) {
            return "读取失败：文件路径不合法（$rel）"
        }
        val segOk = Regex("^[\\w\\-\\u4e00-\\u9fa5][\\w.\\- \\u4e00-\\u9fa5]{0,80}$")
        if (segments.any { !it.matches(segOk) }) return "读取失败：文件名含非法字符或超长"
        val file = File(dir, rel)
        val dirRoot = dir.canonicalPath + File.separator
        if (!file.isFile || !file.canonicalPath.startsWith(dirRoot)) {
            val names = sources.joinToString("、") { it.relativeTo(dir).path.replace('\\', '/') }
            return "项目“$proj”里没有文件“$rel”。现有文件：$names"
        }
        val content = runCatching { file.readText(Charsets.UTF_8) }.getOrElse {
            return "读取失败：无法读取 $proj/$rel（${it.message}）"
        }
        return "「$proj/$rel」当前完整源码（${content.length} 字符）：\n$content"
    }

    private fun mimeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "json" -> "application/json"
        "js", "mjs" -> "text/javascript"
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "md", "markdown" -> "text/markdown"
        "xml" -> "application/xml"
        "yaml", "yml" -> "text/yaml"
        "txt", "log" -> "text/plain"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        else -> "text/plain"
    }

    // ═══════════════════════════════════════════════════
    // 基础工具
    // ═══════════════════════════════════════════════════

    /** GET 抓取并按实际编码解码，返回 (解码文本) */
    private fun rawGet(
        url: String,
        connectTimeout: Int = 10000,
        readTimeout: Int = 15000,
        headers: Map<String, String> = emptyMap(),
    ): String {
        // 走 NetGuard 而不是自己 openConnection：准入判定与逐跳重定向复查只有一份实现
        val conn = NetGuard.open(url, "GET", headers, connectTimeout, readTimeout)
        try {
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code: ${conn.responseMessage}")
            val bytes = conn.inputStream.use { readLimited(it) }
            val cs = runCatching {
                Charset.forName(detectCharset(conn.getHeaderField("Content-Type"), bytes))
            }.getOrDefault(Charsets.UTF_8)
            return String(bytes, cs)
        } finally {
            conn.disconnect()
        }
    }

    /** 受限读取响应字节，超限抛错避免内存击穿 */
    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
            if (total > MAX_BODY_BYTES) throw IOException("网页响应过大（>${MAX_BODY_BYTES / 1024 / 1024}MB），已放弃")
        }
        return out.toByteArray()
    }

    /** 推断网页编码：HTTP 头 charset > HTML meta charset > UTF-8 */
    private fun detectCharset(contentType: String?, bytes: ByteArray): String {
        Regex("charset\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)
            .find(contentType.orEmpty())?.let { return it.groupValues[1] }
        val head = String(bytes, Charsets.ISO_8859_1).take(4096)
        Regex("<meta[^>]+charset\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)
            .find(head)?.let { return it.groupValues[1] }
        return "UTF-8"
    }

    /** 剥离 HTML 标签并解码常见实体，压缩空白后返回纯文本 */
    private fun stripHtml(html: String): String {
        if (html.isBlank()) return ""
        var s = html
        s = s.replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        s = s.replace(Regex("<[^>]+>"), " ")
        s = htmlUnescape(s)
        s = s.replace(Regex("[\\t\\r]+"), " ")
        s = s.replace(Regex("\\n\\s*\\n+"), "\n")
        return s.trim()
    }

    private fun htmlUnescape(s: String): String = s
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&ldquo;", "“")
        .replace("&rdquo;", "”")
        .replace("&hellip;", "…")
        .replace("&middot;", "·")
        .replace("&times;", "×")
}
