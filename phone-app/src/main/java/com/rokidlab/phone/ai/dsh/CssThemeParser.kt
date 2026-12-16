package com.rokidlab.phone.ai.dsh

/**
 * dsh 主题/皮肤包「CSS 变量 → Lab 全局配色」解析器（2026-11-24，配色通道）。
 *
 * 🚨 边界（与 DshWallpaperImporter/DshPetSkinImporter 同一条诚实边界）：只解析 CSS 文本，
 * 不执行包内任何 JS/Cordis 代码。形象类皮肤（client-ui-skin 等）没有 webgui 宿主搬不动 UI，
 * 但包里的**配色变量**是纯数据——提取出来映射到 Lab 色板槽位（BrewColors）即可全局换色，
 * Lab 色板本身是运行时 getter（`BrewBg get() = BrewThemeManager.currentColors.bg`），
 * 换色天然生效于所有页面。
 *
 * 实证样板（PC 解包，见 docs/dsh-theme-wallpaper-desktop-eval.md）：
 * - dsh-theme-windowsxp：174 个变量（--xp-face/--xp-blue/--xp-pane/--xp-text）
 * - dsh-theme-acid-noir：4 个变量（--an-accent/-structure/-event/-warning，**没有 bg**）
 * - 语义词根：brand/accent/bg/face/pane/text/highlight/border/warning/event/structure
 *
 * 设计约束：**纯 JVM**（不依赖 android/compose，可单测）；产出 17 个 Lab 色板槽位的
 * `#RRGGBB`（槽位名与 BrewColors 字段一一对应）。槽位不足时确定性推导
 * （明暗 shift / 文字混色），强调色不足时回退内置冰蓝模块色，保证任何主题都能出
 * 一套完整可用的 17 色。
 */
internal object CssThemeParser {

    /** 输出槽位（BrewColors 字段名 → #RRGGBB），共 17 个。 */
    val SLOTS = listOf(
        "bg", "panel", "panelAlt", "panelHi",
        "textBright", "text", "muted", "dim",
        "border",
        "store", "chat", "mirror", "projection", "fileManager", "adbTools", "hidGamepad", "settings",
    )

    // ── 内置冰蓝兜底（与 CoolBlueColors 保持一致；纯 JVM 文件不能引 compose Color，故重复常量）──
    private const val FALLBACK_BG = 0xFFF0F5FFL
    private val FALLBACK_MODULES = listOf(
        0xFFE85D3FL, 0xFF00D2D3L, 0xFF00B894L, 0xFF6C5CE7L,
        0xFFF39C12L, 0xFF0984E3L, 0xFFE17055L, 0xFF5A7BA0L,
    )
    private val MODULE_SLOT_KEYS = listOf(
        "store", "chat", "mirror", "projection", "fileManager", "adbTools", "hidGamepad", "settings",
    )

    // ── CSS 变量提取 ─────────────────────────────────────────

    /**
     * 提取 `--name: value`（纯函数可测）：去注释 → 正则扫描。同名变量**后者覆盖**
     * （CSS 级联语义）。返回 name（不含 `--`，小写）→ 原始值。
     * 值不含换行（颜色声明不跨行；跨行渐变本就被 parseColor 跳过）且剥掉引号——
     * 后者让文本扫描兜底（yml/json 里 `--x: "#hex"`）与 CSS 共用同一条解析路径。
     */
    fun extractVars(css: String): Map<String, String> {
        val cleaned = css.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ")
        val out = LinkedHashMap<String, String>()
        // `"?` 桥（dsh-theme-songgrid 实证）：不少包把颜色 token 写在 JS 对象里——
        // `"--dsw-alias-bg-base": "#F7F5EF"`，名与冒号之间隔着闭合引号，不桥接则
        // 整包颜色全漏（只剩模板 CSS 里的零星变量，matched<2 被判无配色拒装）。
        val re = Regex("--([A-Za-z0-9_-]+)\\s*\"?\\s*:\\s*([^;{}\\n]+)")
        for (m in re.findAll(cleaned)) {
            val name = m.groupValues[1].lowercase()
            // JS 对象条目以逗号结尾（CSS 声明的 ; 不在捕获内）：先剥尾逗号再剥引号
            val value = m.groupValues[2].trim().trimEnd(',').trim().trim('\'', '"').trim()
            if (value.isNotEmpty()) out[name] = value
        }
        return out
    }

    /**
     * 主题自带的「配色变体」提取（2026-12-15，主题可映射字段）：不少 dsh 主题把可切换的
     * 色板写在 `body.<主题类> { --accent: ... }` 规则块里（如 endfield 的武陵青/重燃赤），
     * 默认配色写在普通 `body { ... }` 块里。这里静态扫描这些规则，按「变体 id → Lab 17 槽位」
     * 预先映射好，供配置页写入 `palette` 设置时直接换色。
     *
     * 纯 JVM、不执行 JS；识别不出默认块或至少一个变体 → 空表（调用方如实回退）。
     */
    fun extractPalettes(text: String, baseVars: Map<String, String>): Map<String, Map<String, String>> {
        if (text.isBlank()) return emptyMap()
        val cleaned = text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ")
        // 显式映射表：const PALETTE_CLASSES = { wuling: 'theme-endfield-wuling', ... }
        val classMap = LinkedHashMap<String, String>()
        Regex("PALETTE_CLASSES\\s*=\\s*\\{([^{}]*)\\}")
            .find(cleaned)?.groupValues?.get(1)?.let { block ->
                Regex("([A-Za-z0-9_-]+)\\s*:\\s*['\"]([A-Za-z0-9_-]+)['\"]")
                    .findAll(block).forEach { classMap[it.groupValues[1]] = it.groupValues[2] }
            }
        val ruleRe = Regex("(?:^|[{};\\s])body(\\.([A-Za-z0-9_-]+))?\\s*\\{([^{}]*)\\}")
        val defaultBlock = LinkedHashMap<String, String>()
        val variantBlocks = LinkedHashMap<String, LinkedHashMap<String, String>>()
        for (m in ruleRe.findAll(cleaned)) {
            val cls = m.groupValues[2]
            val vars = extractVars(m.groupValues[3])
            if (vars.isEmpty()) continue
            if (cls.isEmpty()) {
                defaultBlock.putAll(vars)
            } else if (vars.values.any { parseColor(it, vars) != null }) {
                variantBlocks.getOrPut(cls) { LinkedHashMap() }.putAll(vars)
            }
        }
        if (variantBlocks.isEmpty()) return emptyMap()
        val classToId = HashMap<String, String>()
        classMap.forEach { (id, cls) -> classToId[cls] = id }
        // 没有显式映射表时取类名末段（theme-endfield-wuling → wuling）
        variantBlocks.keys.forEach { cls -> classToId.getOrPut(cls) { cls.substringAfterLast('-') } }

        // baseVars 先叠回普通 body 块：整文件扫描时同名变量是「后者覆盖」，
        // 默认强调色会被文件后面的变体块污染，必须用默认块还原。
        val base = LinkedHashMap(baseVars)
        base.putAll(defaultBlock)
        val defaultMapped = mapTheme(base)?.slots ?: return emptyMap()
        val defaultId = Regex("palette\\s*:\\s*['\"]([A-Za-z0-9_-]+)['\"]")
            .find(cleaned)?.groupValues?.get(1) ?: "default"
        val out = LinkedHashMap<String, Map<String, String>>()
        out[defaultId] = defaultMapped
        for ((cls, vars) in variantBlocks) {
            val id = classToId[cls] ?: continue
            if (id == defaultId) continue
            val merged = LinkedHashMap(base)
            merged.putAll(vars)
            val slots = mapTheme(merged)?.slots ?: continue
            if (slots != defaultMapped) out[id] = slots
        }
        return if (out.size >= 2) out else emptyMap()
    }

    private val VAR_REF = Regex("var\\(\\s*--([A-Za-z0-9_-]+)\\s*(?:,\\s*([^)]+))?\\)")

    /**
     * 颜色值解析（纯函数可测）：支持 #rgb/#rgba/#rrggbb/#rrggbbaa、rgb()/rgba()、
     * hsl()/hsla()、oklch()、常用命名色、var() 引用链（含 fallback，深度 ≤5）。
     * 渐变/图片/透明/解析失败 → null（提取器语义：不是配色就跳过）。
     * 返回打包 ARGB Long。
     */
    fun parseColor(rawIn: String, vars: Map<String, String>, depth: Int = 0): Long? {
        if (depth > 5) return null
        var v = rawIn.trim().lowercase()
        // var() 引用替换（值内联引用，如 `rgb(var(--r) ...)`）：循环替换到稳定，防嵌套链
        repeat(5) {
            if (!v.contains("var(")) return@repeat
            v = VAR_REF.replace(v) { m ->
                vars[m.groupValues[1]]?.trim() ?: m.groupValues[2].trim()
            }
        }
        if (v.isEmpty() || v == "transparent" || v.contains("gradient") ||
            v.startsWith("url(") || v.contains("var(") // 未定义的 var（无 fallback）替换不掉
        ) return null
        return when {
            v.startsWith("#") -> parseHex(v)
            v.startsWith("rgb") -> parseRgb(v)
            v.startsWith("hsl") -> parseHsl(v)
            v.startsWith("oklch") -> parseOklch(v)
            else -> NAMED_COLORS[v]
        }
    }

    private fun parseHex(v: String): Long? {
        val h = v.removePrefix("#")
        val digits = h.map { Character.digit(it, 16) }
        if (digits.any { it < 0 }) return null
        return when (digits.size) {
            3 -> pack(0xFFL, expand(digits[0]), expand(digits[1]), expand(digits[2]))
            4 -> pack(alphaOfPair(digits[2], digits[3]), expand(digits[0]), expand(digits[1]), expand(digits[2]))
            6 -> pack(0xFFL, pair(digits[0], digits[1]), pair(digits[2], digits[3]), pair(digits[4], digits[5]))
            8 -> pack(pair(digits[6], digits[7]), pair(digits[0], digits[1]), pair(digits[2], digits[3]), pair(digits[4], digits[5]))
            else -> null
        }
    }

    private fun expand(hi: Int) = (hi * 16 + hi).toLong()
    private fun pair(hi: Int, lo: Int) = (hi * 16 + lo).toLong()
    private fun alphaOfPair(hi: Int, lo: Int) = pair(hi, lo)

    /** 数字 tokens：原始文本 + 原始数值 + 是否百分比（% 不预乘 2.55——100*2.55=254.999... 会截成 254） */
    private data class Tok(val raw: String, val num: Double, val isPercent: Boolean)

    private fun tokens(v: String): List<Tok> =
        Regex("-?[0-9]*\\.?[0-9]+%?").findAll(v).map {
            if (it.value.endsWith("%")) Tok(it.value, it.value.removeSuffix("%").toDouble(), true)
            else Tok(it.value, it.value.toDouble(), false)
        }.toList()

    /**
     * CSS alpha 语义：百分比 p% → p/100×255；纯数字 0..1 → ×255；>1 视为 0-255 旧写法。
     * （`rgba(0,0,255,1)` 的 1 是"全不透明"，不是 alpha=1/255——不判 0..1 会错成透明。）
     */
    private fun alphaFromTok(t: Tok?): Long {
        if (t == null) return 0xFFL
        return if (t.isPercent) {
            Math.round(t.num / 100.0 * 255.0).coerceIn(0, 255).toLong()
        } else {
            val d = t.num
            if (d <= 1.0) Math.round(d * 255.0).coerceIn(0, 255).toLong()
            else d.toInt().coerceIn(0, 255).toLong()
        }
    }

    /** 0-255 通道值：% 按 p/100×255（round 防 254.9999 截断），数字钳 0..255 */
    private fun chan(t: Tok): Long =
        Math.round(if (t.isPercent) t.num / 100.0 * 255.0 else t.num).coerceIn(0, 255).toLong()

    private fun parseRgb(v: String): Long? {
        val ts = tokens(v)
        if (ts.size < 3) return null
        return pack(alphaFromTok(ts.getOrNull(3)), chan(ts[0]), chan(ts[1]), chan(ts[2]))
    }

    private fun parseHsl(v: String): Long? {
        val ts = tokens(v)
        if (ts.size < 3) return null
        // s/l 用原始文本：百分比按 p/100（0-255 尺度对 s/l 是错的——hsl(0,100%,50%)
        // 的 l 会被 2.55 预乘搞成 0.4999...，浮点误差让 r 掉到 254）
        fun norm(t: Tok) = if (t.isPercent) t.num / 100.0 else t.num / 255.0
        val (r, g, b) = hslToRgb(ts[0].num, norm(ts[1]), norm(ts[2]))
        return pack(
            alphaFromTok(ts.getOrNull(3)),
            (r * 255).toInt().toLong(), (g * 255).toInt().toLong(), (b * 255).toInt().toLong(),
        )
    }

    private fun hslToRgb(hIn: Double, s: Double, l: Double): Triple<Double, Double, Double> {
        val c = (1 - Math.abs(2 * l - 1)) * s
        val hp = (((hIn % 360) + 360) % 360) / 60.0
        val x = c * (1 - Math.abs((hp % 2) - 1))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val m = l - c / 2
        return Triple(r1 + m, g1 + m, b1 + m)
    }

    // ── OKLCH → sRGB（标准 OKLab 矩阵，Björn Ottosson）─────────
    private fun parseOklch(v: String): Long? {
        val ts = tokens(v)
        if (ts.size < 3) return null
        // L 用原始文本：p% → p/100（×2.55 的 0-255 尺度会把 62.7% 变成 0.627 之外的怪值）
        val l = if (ts[0].raw.endsWith("%")) ts[0].raw.removeSuffix("%").toDouble() / 100.0 else ts[0].num
        val a = ts[1].num * Math.cos(Math.toRadians(ts[2].num))
        val b = ts[1].num * Math.sin(Math.toRadians(ts[2].num))
        val l_ = l + 0.3963377774 * a + 0.2158037573 * b
        val m_ = l - 0.1055613458 * a - 0.0638541728 * b
        val s_ = l - 0.0894841775 * a - 1.2914855480 * b
        val ll = l_ * l_ * l_
        val mm = m_ * m_ * m_
        val ss = s_ * s_ * s_
        val r = +4.0767416621 * ll - 3.3077115913 * mm + 0.2309699292 * ss
        val g = -1.2684380046 * ll + 2.6097574011 * mm - 0.3413193965 * ss
        val bl = -0.0041960863 * ll - 0.7034186147 * mm + 1.7076147010 * ss
        return pack(
            alphaFromTok(ts.getOrNull(3)), gamma(r).let { (it * 255).toInt().toLong() },
            gamma(g).let { (it * 255).toInt().toLong() }, gamma(bl).let { (it * 255).toInt().toLong() },
        )
    }

    private fun gamma(c: Double): Double {
        val v = c.coerceIn(0.0, 1.0)
        return if (v <= 0.0031308) v * 12.92 else 1.055 * Math.pow(v, 1.0 / 2.4) - 0.055
    }

    private val NAMED_COLORS = mapOf(
        "white" to 0xFFFFFFFFL, "black" to 0xFF000000L, "red" to 0xFFFF0000L,
        "green" to 0xFF008000L, "lime" to 0xFF00FF00L, "blue" to 0xFF0000FFL,
        "orange" to 0xFFFFA500L, "yellow" to 0xFFFFFF00L, "purple" to 0xFF800080L,
        "pink" to 0xFFFFC0CBL, "gray" to 0xFF808080L, "grey" to 0xFF808080L,
        "silver" to 0xFFC0C0C0L, "maroon" to 0xFF800000L, "navy" to 0xFF000080L,
        "olive" to 0xFF808000L, "teal" to 0xFF008080L, "aqua" to 0xFF00FFFFL,
        "cyan" to 0xFF00FFFFL, "fuchsia" to 0xFFFF00FFL, "magenta" to 0xFFFF00FFL,
        "gold" to 0xFFFFD700L, "coral" to 0xFFFF7F50L, "salmon" to 0xFFFA8072L,
        "tomato" to 0xFFFF6347L, "steelblue" to 0xFF4682B4L, "skyblue" to 0xFF87CEEBL,
        "darkgray" to 0xFFA9A9A9L, "darkgrey" to 0xFFA9A9A9L, "lightgray" to 0xFFD3D3D3L,
        "lightgrey" to 0xFFD3D3D3L, "dimgray" to 0xFF696969L, "dimgrey" to 0xFF696969L,
        "beige" to 0xFFF5F5DCL, "ivory" to 0xFFFFFFF0L, "khaki" to 0xFFF0E68CL,
    )

    private fun pack(a: Long, r: Long, g: Long, b: Long): Long =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    // ── 槽位映射 ─────────────────────────────────────────────

    /** 槽位词根（按优先级排）；包含式匹配（--xp-pane 命中 pane）。 */
    private val BG_ROOTS = listOf("bg", "background", "body", "base", "face", "surface")
    private val BG_EXCLUDE = listOf("secondary", "alt", "hi", "panel", "image", "img", "hover", "active", "hover")
    private val PANEL_ROOTS = listOf("pane", "panel", "surface", "card", "secondary")
    private val BORDER_ROOTS = listOf("border", "structure", "stroke", "divider")
    private val TEXT_ROOTS = listOf("text", "fg", "foreground", "font-color")
    private val TEXT_EXCLUDE = listOf("secondary", "muted", "dim", "light", "dark", "placeholder", "bg", "panel", "border")
    private val MUTED_ROOTS = listOf("muted", "dim", "text-secondary", "subtext", "placeholder", "secondary")

    /**
     * 强调色词根（rank 小者优先）：命中这些词根的变量是"有语义的强调色"，
     * 排在不命中任何词根但足够饱和的裸色之前。
     */
    private val ACCENT_KEYS = listOf(
        "accent", "brand", "primary", "highlight", "warning", "event",
        "success", "error", "danger", "info", "active", "selected", "link", "button",
    )

    /** 强调色候选排除：底色/面板/文字/边框类变量不进强调色池 */
    private val POOL_EXCLUDE = BG_ROOTS + PANEL_ROOTS + TEXT_ROOTS + BORDER_ROOTS +
        listOf("muted", "dim", "secondary", "shadow", "font", "width", "size", "radius", "blur")

    /**
     * 变量映射 → 17 槽位配色。确定性规则：
     * 1. 解析所有变量值（var 链/渐变/图片跳过）；
     * 2. 按词根优先级挑 bg / textBright / border，强调色池按 (词根 rank, 名字字典序) 排序
     *    去重后依次填 8 个模块色（不足循环，缺省回退冰蓝）；
     * 3. 派生缺失槽位：panel* 按明暗方向 shift，text 系从 textBright 向 bg 混色；
     * 4. 对比度兜底：textBright 对 bg < 3.0 时改用黑/白里对比更强者（仍 < 2.5 判不可用）；
     *    模块色对 bg < 1.8 时回退冰蓝该槽位色。
     *
     * 没有 bg 的包（如 acid-noir 只有 4 个强调变量）不判失败：沿用冰蓝底色，
     * 只换模块强调色——这正是"形象类皮肤没有 webgui 宿主"时**能搬的那部分**。
     * bg 与强调池都拿不到 → null（"包内无可识别配色变量"）。
     */
    fun mapTheme(vars: Map<String, String>): MappedTheme? {
        val resolved = LinkedHashMap<String, Long>()
        for ((name, value) in vars) {
            parseColor(value, vars)?.let { resolved[name] = it }
        }

        fun findSlot(roots: List<String>, exclude: List<String> = emptyList()): Long? {
            for (root in roots) {
                for (name in resolved.keys.sorted()) { // 字典序确定性
                    if (exclude.any { name.contains(it) }) continue
                    if (name.contains(root)) return resolved[name]
                }
            }
            return null
        }

        val bgExplicit = findSlot(BG_ROOTS, BG_EXCLUDE)
        val bg = opaque(bgExplicit ?: FALLBACK_BG)
        val isLight = luminance(bg) > 0.5
        val opposite = if (isLight) 0xFF000000L else 0xFFFFFFFFL

        // 强调色池（含词根 rank）
        data class Cand(val rank: Int, val name: String, val color: Long)
        val pool = ArrayList<Cand>()
        for (name in resolved.keys.sorted()) {
            if (POOL_EXCLUDE.any { name.contains(it) }) continue
            val c = resolved[name]!!
            val rank = ACCENT_KEYS.indexOfFirst { name.contains(it) }
            if (rank >= 0) pool.add(Cand(rank, name, c))
            else if (saturation(c) > 0.18) pool.add(Cand(100, name, c))
        }
        if (bgExplicit == null && pool.isEmpty()) return null

        // 底色系：显式 → 派生
        val panelExplicit = findSlot(PANEL_ROOTS)
        val panel = panelExplicit ?: shift(bg, opposite, 0.06f)
        val panelAlt = shift(bg, opposite, 0.12f)
        val panelHi = shift(bg, opposite, 0.18f)
        val borderExplicit = findSlot(BORDER_ROOTS)
        val border = opaque(borderExplicit ?: shift(bg, opposite, 0.24f))

        // 文字系：显式 → 黑/白对挑；对比度不足再兜底
        var textBrightRaw = findSlot(TEXT_ROOTS, TEXT_EXCLUDE)
        val textExplicit = textBrightRaw != null
        if (textBrightRaw == null || contrast(textBrightRaw, bg) < 3.0) {
            val black = contrast(0xFF000000L, bg)
            val white = contrast(0xFFFFFFFFL, bg)
            val picked = if (black >= white) 0xFF000000L else 0xFFFFFFFFL
            // 黑/白都撑不起可读性 → bg 是中间灰的怪包，如实判不可用
            if (contrast(picked, bg) < 2.5) return null
            textBrightRaw = picked
        }
        val textBright = opaque(textBrightRaw)
        val text = opaque(mix(textBright, bg, 0.30f))
        val muted = opaque(mix(textBright, bg, 0.55f))
        val dim = opaque(mix(textBright, bg, 0.75f))

        // 八模块色：强调池按 (rank, name) 去重后依次填，不足循环，缺省回退冰蓝
        val deduped = LinkedHashMap<Long, Long>()
        pool.sortedWith(compareBy({ it.rank }, { it.name })).forEach { cand ->
            val opaqueC = opaque(over(bg, cand.color))
            if (!deduped.containsKey(opaqueC)) deduped[opaqueC] = opaqueC
        }
        val accents = deduped.keys.toList()
        val slots = HashMap<String, String>()
        slots["bg"] = hex(bg)
        slots["panel"] = hex(opaque(panel))
        slots["panelAlt"] = hex(panelAlt)
        slots["panelHi"] = hex(panelHi)
        slots["textBright"] = hex(textBright)
        slots["text"] = hex(text)
        slots["muted"] = hex(muted)
        slots["dim"] = hex(dim)
        slots["border"] = hex(border)
        MODULE_SLOT_KEYS.forEachIndexed { i, key ->
            val picked = if (accents.isNotEmpty()) accents[i % accents.size] else FALLBACK_MODULES[i]
            // 阈值 1.4：强到看不见才算失败——浅底上的柔和强调（如 #FFB347 对 #F0F5FF≈1.63）
            // 仍有可辨度，一刀 1.8 会把大量暖色强调错杀成冰蓝兜底
            val finalC = if (accents.isNotEmpty() && contrast(picked, bg) < 1.4) FALLBACK_MODULES[i] else picked
            slots[key] = hex(finalC)
        }
        // matched：显式命中的槽位/变量数（bg/panel/text/border + 池来源数）——
        // "包内有没有真配色"的证据
        val matched = (if (bgExplicit != null) 1 else 0) +
            (if (panelExplicit != null) 1 else 0) +
            (if (textExplicit) 1 else 0) +
            (if (borderExplicit != null) 1 else 0) +
            pool.size
        return MappedTheme(slots, matched)
    }

    data class MappedTheme(
        /** 17 槽位 → #RRGGBB（键名 = BrewColors 字段名） */
        val slots: Map<String, String>,
        /** 包内显式命中并参与映射的变量数（< 2 视为"没有真配色"，由调用方拒绝） */
        val matched: Int,
    )

    // ── 颜色算术（纯 JVM）────────────────────────────────────

    private fun opaque(c: Long): Long = c or 0xFF000000L

    /** src 按 alpha 合成到 dst 上（返回不透明结果） */
    private fun over(dst: Long, src: Long): Long {
        val sa = ((src ushr 24) and 0xFF) / 255.0
        fun ch(dstC: Long, srcC: Long) = srcC * sa + dstC * (1 - sa)
        val r = ch((dst ushr 16) and 0xFF, (src ushr 16) and 0xFF)
        val g = ch((dst ushr 8) and 0xFF, (src ushr 8) and 0xFF)
        val b = ch(dst and 0xFF, src and 0xFF)
        return pack(0xFF, r.toLong(), g.toLong(), b.toLong())
    }

    /** a 向 b 混 t（0=纯 a，1=纯 b） */
    private fun mix(a: Long, b: Long, t: Float): Long {
        fun ch(ac: Long, bc: Long) = (ac * (1 - t) + bc * t).toLong()
        return pack(0xFF, ch((a ushr 16) and 0xFF, (b ushr 16) and 0xFF), ch((a ushr 8) and 0xFF, (b ushr 8) and 0xFF), ch(a and 0xFF, b and 0xFF))
    }

    /** 向反方向（亮底向黑 / 暗底向白）推 t —— 派生面板层次用 */
    private fun shift(c: Long, opposite: Long, t: Float) = mix(c, opposite, t)

    private fun saturation(c: Long): Double {
        val r = ((c ushr 16) and 0xFF).toDouble()
        val g = ((c ushr 8) and 0xFF).toDouble()
        val b = (c and 0xFF).toDouble()
        return (maxOf(r, g, b) - minOf(r, g, b)) / 255.0
    }

    /** WCAG 相对亮度对比度 */
    fun contrast(a: Long, b: Long): Double {
        fun lum(c: Long): Double {
            fun f(v: Long): Double {
                val s = v / 255.0
                return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * f((c ushr 16) and 0xFF) + 0.7152 * f((c ushr 8) and 0xFF) + 0.0722 * f(c and 0xFF)
        }
        val l1 = lum(a)
        val l2 = lum(b)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    private fun luminance(c: Long): Double {
        val r = ((c ushr 16) and 0xFF)
        val g = ((c ushr 8) and 0xFF)
        val b = (c and 0xFF)
        return (r * 0.299 + g * 0.587 + b * 0.114) / 255.0
    }

    private fun hex(c: Long): String = String.format("#%06X", c and 0xFFFFFF)
}
