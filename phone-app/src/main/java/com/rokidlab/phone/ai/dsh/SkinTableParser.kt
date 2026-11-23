package com.rokidlab.phone.ai.dsh

/**
 * dsh 主题包「多皮肤拆包」解析器（2026-11-24，通用机制第一批）：
 * 从包内混淆后的 `client.js` 里**静态正则解析**皮肤表——每个包用模板字符串内嵌
 * 每套皮肤的背景线稿 / mark 徽章 SVG（如 eva 包的 `T1={"01":{backdropRight:x1,mark:N1},…}`，
 * 变量名混淆、每版会变），按皮肤 key 拆成独立主题档案。
 *
 * 🚨 边界（与 DshThemeImporter 同一条诚实边界）：只对源码做**正则文本扫描**，不执行任何 JS。
 * 混淆变量名不可依赖——解析全部走**结构特征**（键名 backdropRight/mark、模板字符串以
 * `<svg` 开头、`palette:{accent:"#hex",…}` 形态），每一步都容错、拿不到就如实回落：
 * 解析失败 = 没有多皮肤 = 导入器走既有的单主题行为，不影响任何现有功能。
 *
 * eva 包实证结构（minify 后一行版，2026-11-24 解包核对）：
 * ```
 * var J=Object.freeze({accent:"#d8262e",marking:"#f06a22",green:"#3fe08a",markText:"#fff3e6"})
 * var x1=`<svg …560x1000…>`              // 皮肤 01 背景线稿
 * var $1=`<svg …>`                        // 皮肤 02 背景线稿
 * var N1=`<svg …48x48…>`                  // 皮肤 01 mark 徽章
 * var z1=`<svg …320x260…>`                // 两套皮肤共享的角落线稿（backdropLeft）
 * var T1={"01":{backdropRight:x1,mark:N1},"02":{backdropRight:$1,mark:E1}}
 * var x2={id:"01",label:{zh:"初号机",en:"Unit-01"},…,palette:{bg:"#…",accent:"#…",marking:"#…",…}}
 * function Q1(e,Q){…e.replace(/#(?:d8262e|…)/gi,n=>a[n]??n)}  // 按激活单位替换默认 hex
 * ```
 */
internal object SkinTableParser {

    /** 单个 SVG 模板字符串字节天花板（实测背景线稿 ~154KB，留足余量） */
    const val MAX_SVG_CHARS = 600 * 1024

    /** 皮肤表最多拆多少套（防御病态包） */
    const val MAX_SKINS = 8

    /** 参与解析的脚本文件数上限（按路径排序取前 N） */
    const val MAX_FILES = 8

    /** 单文件解析天花板 */
    const val MAX_FILE_BYTES = 1024 * 1024

    /**
     * 一套皮肤：key（"01"）+ 背景/角落/mark 的 SVG 源码 + 对应单位（文案/色板，可能缺失）。
     * 文案字段（hero/brand/boot，2026-11-24 补全）：全部已反转义，null = 单位没定义。
     */
    data class Skin(
        val key: String,
        val backdropSvg: String?,
        val markSvg: String?,
        /** 单位中文名（label.zh；无对应单位定义 → null） */
        val unitLabelZh: String?,
        /** 单位英文名（label.en；无 → null） */
        val unitLabelEn: String?,
        /** 单位色板（语义名 → #hex；无 → 空表，导入器回落 CSS 提取色） */
        val palette: Map<String, String>,
        /** 空会话主标题（hero.ja，如「弐号機、発進」） */
        val heroTitle: String?,
        /** 空会话副标题（hero.en，如「EVANGELION UNIT-02 · LAUNCH」） */
        val heroSubtitle: String?,
        /** 侧栏品牌字（kanji，如「弐号機」） */
        val brandTitle: String?,
        /** 开机标题卡主行（title.ja，如「弐号機 起動」） */
        val bootTitle: String?,
        /** 开机标题卡副行（title.en，如「EVANGELION UNIT-02 · ACTIVATED」） */
        val bootSubtitle: String?,
        /** 开机 TTS 台词（title.voice，如「エヴァンゲリオン弐号機、起動。」） */
        val bootVoice: String?,
        // ── 开机 cinema 确认门/最终台词（2026-11-24 完整复刻 DSH cinema 剧本）──
        /** 确认门主文案（confirm.ja，如「セカンドチルドレン、搭乗確認」） */
        val confirmJa: String?,
        /** 确认门副文案（confirm.en，如 SECOND CHILDREN — CONFIRM BOARDING） */
        val confirmEn: String?,
        /** 确认门 TTS 台词（confirm.voice） */
        val confirmVoice: String?,
        /** 最终台词主行（final.ja，如「シンクロ率 100%、ハーモニクス正常」） */
        val finalJa: String?,
        /** 最终台词副行（final.en，如 SYNC RATIO 100% — HARMONICS NORMAL） */
        val finalEn: String?,
        /** 最终台词 TTS（final.voice） */
        val finalVoice: String?,
        /** 同步率冻结值（syncStop，如 99.2；null = 用 99.2 默认） */
        val syncStop: Double?,
    ) {
        constructor(
            key: String,
            backdropSvg: String?,
            markSvg: String?,
            unitLabelZh: String?,
            unitLabelEn: String?,
            palette: Map<String, String>,
        ) : this(
            key, backdropSvg, markSvg, unitLabelZh, unitLabelEn, palette,
            null, null, null, null, null, null, null,
            null, null, null, null, null, null,
        )
    }

    data class Result(
        val skins: List<Skin>,
        /** 两套皮肤共享的角落线稿（backdropLeft；拿不到 → null） */
        val backdropLeftSvg: String?,
        /**
         * Q1 同款「默认 hex → 语义名」映射（来自 J 形态的冻结表）：
         * 存在时导入器把每套皮肤 SVG 里的默认 hex 替换成该皮肤单位的配色（复刻 Q1 效果）；
         * 拿不到 → SVG 原样落盘（默认配色即第一套皮肤的配色，可接受）。
         */
        val defaultHexes: Map<String, String>,
        /** 包内带 NERV briefing 排版标记 → 主题档案标 layoutStyle="nerv"（聊天气泡走 EVA 风格） */
        val nervTypography: Boolean,
    ) {
        val hasSkins: Boolean get() = skins.isNotEmpty()
    }

    private val SVG_VAR_RE = Regex("(?:var|let|const)\\s+([A-Za-z_$][\\w$]*)\\s*=\\s*`(<svg[\\s\\S]*?)`;")
    private val SKIN_TABLE_RE =
        Regex("[\"']([\\w.-]{1,16})[\"']\\s*:\\s*\\{\\s*backdropRight\\s*:\\s*([A-Za-z_$][\\w$]*)\\s*,\\s*mark\\s*:\\s*([A-Za-z_$][\\w$]*)\\s*\\}")
    private val BACKDROP_LEFT_RE = Regex("backdropLeft\\s*:\\s*(?:Q1\\s*\\(\\s*)?([A-Za-z_$][\\w$]*)")
    private val DEFAULT_HEX_RE =
        Regex("\\{\\s*accent\\s*:\\s*\"(#[0-9a-fA-F]{3,8})\"\\s*,\\s*marking\\s*:\\s*\"(#[0-9a-fA-F]{3,8})\"\\s*,\\s*green\\s*:\\s*\"(#[0-9a-fA-F]{3,8})\"\\s*,\\s*markText\\s*:\\s*\"(#[0-9a-fA-F]{3,8})\"\\s*\\}")
    private val UNIT_ID_RE = Regex("id\\s*:\\s*\"([\\w-]{1,12})\"")
    private val UNIT_PALETTE_RE = Regex("palette\\s*:\\s*\\{([^{}]+)\\}")
    private val HEX_PAIR_RE = Regex("([A-Za-z][\\w]*)\\s*:\\s*\"(#[0-9a-fA-F]{3,8})\"")
    private val LABEL_ZH_RE = Regex("label\\s*:\\s*\\{\\s*zh\\s*:\\s*\"([^\"]+)\"")
    private val LABEL_EN_RE = Regex("label\\s*:\\s*\\{\\s*zh\\s*:\\s*\"[^\"]+\"\\s*,\\s*en\\s*:\\s*\"([^\"]+)\"")
    private val NAME_EN_RE = Regex("nameEn\\s*:\\s*\"([^\"]+)\"")
    private val HERO_RE = Regex("hero\\s*:\\s*\\{\\s*ja\\s*:\\s*\"([^\"]+)\"\\s*,\\s*en\\s*:\\s*\"([^\"]+)\"\\s*\\}")
    private val BOOT_TITLE_RE =
        Regex("title\\s*:\\s*\\{[^{}]*?ja\\s*:\\s*\"([^\"]+)\"\\s*,\\s*en\\s*:\\s*\"([^\"]+)\"\\s*,\\s*voice\\s*:\\s*\"([^\"]+)\"")
    // 开机 cinema 台词（2026-11-24）：confirm 在单位定义窗口内、final 是包级共享
    // 常量（`const FINAL = { id:"final", ja… }`，minify 后变量名混淆但 id:"final" 字符串保留）
    private val CONFIRM_RE =
        Regex("\\{\\s*id\\s*:\\s*\"confirm\"[^{}]*?ja\\s*:\\s*\"([^\"]+)\"\\s*,\\s*en\\s*:\\s*\"([^\"]+)\"\\s*,\\s*voice\\s*:\\s*\"([^\"]+)\"")
    private val FINAL_RE =
        Regex("\\{\\s*id\\s*:\\s*\"final\"[^{}]*?ja\\s*:\\s*\"([^\"]+)\"\\s*,\\s*en\\s*:\\s*\"([^\"]+)\"\\s*,\\s*voice\\s*:\\s*\"([^\"]+)\"")
    private val SYNC_STOP_RE = Regex("syncStop\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)")
    private val KANJI_RE = Regex("kanji\\s*:\\s*\"([^\"]+)\"")
    private val JS_UNICODE_RE = Regex("\\\\u([0-9a-fA-F]{4})")
    private val JS_HEX_ESC_RE = Regex("\\\\x([0-9a-fA-F]{2})")

    // 窗口 4800 字符：实测 eva 包里 palette 之后的 surfaces/gate/title/hero/voiceName
    // 一路排到 id 后 ~4400 字符（title 4172-4193、hero 4374-4395），2000 会漏
    private const val UNIT_WINDOW_CHARS = 4800
    private const val MAX_UNITS = 8

    /**
     * 解析一段脚本源码（纯函数可单测）。没有皮肤表 → null（调用方继续看下一个文件 /
     * 最终回落单主题行为）。全部特征缺失也只损失新增能力，不影响既有导入路径。
     */
    fun parse(source: String): Result? {
        if (source.length > MAX_FILE_BYTES * 2) return null
        // ── 1) 模板字符串 SVG 变量表（名 → SVG 源码）──
        val svgVars = LinkedHashMap<String, String>()
        for (m in SVG_VAR_RE.findAll(source)) {
            val body = m.groupValues[2]
            if (body.length in 8..MAX_SVG_CHARS) svgVars[m.groupValues[1]] = body
        }
        if (svgVars.isEmpty()) return null
        // ── 2) 皮肤表：{“01”:{backdropRight:var,mark:var},…}；只收变量能解析出 SVG 的条目 ──
        val skins = ArrayList<Skin>()
        for (m in SKIN_TABLE_RE.findAll(source)) {
            if (skins.size >= MAX_SKINS) break
            val key = m.groupValues[1].take(16)
            if (key.isEmpty() || skins.any { it.key == key }) continue
            val backdrop = svgVars[m.groupValues[2]]
            val mark = svgVars[m.groupValues[3]]
            // 背景或 mark 至少解析出一个才算皮肤条目（其余当噪声跳过）
            if (backdrop == null && mark == null) continue
            skins.add(Skin(key, backdrop, mark, null, null, emptyMap()))
        }
        if (skins.isEmpty()) return null
        // ── 3) 共享角落线稿（backdropLeft 引用的第一个变量）──
        val backdropLeft = BACKDROP_LEFT_RE.find(source)
            ?.let { svgVars[it.groupValues[1]] }
            ?.takeIf { it.length in 8..MAX_SVG_CHARS }
        // ── 4) 默认 hex 映射（Q1 的替换源）──
        val defaultHexes = LinkedHashMap<String, String>()
        DEFAULT_HEX_RE.find(source)?.let { m ->
            defaultHexes["accent"] = m.groupValues[1]
            defaultHexes["marking"] = m.groupValues[2]
            defaultHexes["green"] = m.groupValues[3]
            defaultHexes["markText"] = m.groupValues[4]
        }
        // ── 5) 单位定义（id → 命名/文案/色板）：按皮肤 key 对号入座。
        //    只收集皮肤 key 命中的单位——包里散落大量场景 id，窗口扫描会误触别处
        //    的 palette，白收集既浪费又可能撞 MAX 上限把真正的单位挤掉 ──
        val wanted = skins.map { it.key }.toSet()
        val units = parseUnits(source, wanted)
        // final 台词是包级共享常量（units.js 的 FINAL），全源码只找一次，喂给每套皮肤
        val finalM = FINAL_RE.find(source)
        val finalJa = finalM?.groupValues?.get(1)?.let(::unescapeJs)
        val finalEn = finalM?.groupValues?.get(2)?.let(::unescapeJs)
        val finalVoice = finalM?.groupValues?.get(3)?.let(::unescapeJs)
        val merged = skins.map { skin ->
            val unit = units[skin.key]
            if (unit == null) skin
            else skin.copy(
                unitLabelZh = unit.labelZh,
                unitLabelEn = unit.labelEn,
                palette = unit.palette,
                heroTitle = unit.heroJa,
                heroSubtitle = unit.heroEn,
                brandTitle = unit.kanji,
                bootTitle = unit.bootJa,
                bootSubtitle = unit.bootEn,
                bootVoice = unit.bootVoice,
                confirmJa = unit.confirmJa,
                confirmEn = unit.confirmEn,
                confirmVoice = unit.confirmVoice,
                finalJa = finalJa,
                finalEn = finalEn,
                finalVoice = finalVoice,
                syncStop = unit.syncStop,
            )
        }
        return Result(
            skins = merged,
            backdropLeftSvg = backdropLeft,
            defaultHexes = defaultHexes,
            nervTypography = source.contains("briefing typography", ignoreCase = true),
        )
    }

    private data class UnitDef(
        val labelZh: String?,
        val labelEn: String?,
        val palette: Map<String, String>,
        val heroJa: String?,
        val heroEn: String?,
        val kanji: String?,
        val bootJa: String?,
        val bootEn: String?,
        val bootVoice: String?,
        val confirmJa: String?,
        val confirmEn: String?,
        val confirmVoice: String?,
        val syncStop: Double?,
    )

    /**
     * 单位定义扫描：`id:"<key>"` 起的窗口内找 `palette:{…}`（含 accent+marking 才认）。
     * [wanted] = 皮肤 key 集合（只收这些 id；窗口 2000 字符覆盖 id→palette 之间的
     * label/kanji/hero/title 等字段）。同一 key 取首次命中（单位定义在包内只出现一次）。
     */
    private fun parseUnits(source: String, wanted: Set<String>): Map<String, UnitDef> {
        val out = LinkedHashMap<String, UnitDef>()
        for (m in UNIT_ID_RE.findAll(source)) {
            if (out.size >= MAX_UNITS) break
            val key = m.groupValues[1]
            if (key !in wanted || key in out) continue
            val start = m.range.first
            val window = source.substring(start, minOf(source.length, start + UNIT_WINDOW_CHARS))
            val palM = UNIT_PALETTE_RE.find(window) ?: continue
            val hexes = HEX_PAIR_RE.findAll(palM.groupValues[1])
                .associate { it.groupValues[1] to it.groupValues[2] }
            if (!hexes.containsKey("accent") || !hexes.containsKey("marking")) continue
            val zh = LABEL_ZH_RE.find(window)?.groupValues[1]?.let(::unescapeJs)
            val en = (LABEL_EN_RE.find(window)?.groupValues[1]
                ?: NAME_EN_RE.find(window)?.groupValues[1])?.let(::unescapeJs)
            val hero = HERO_RE.find(window)
            val boot = BOOT_TITLE_RE.find(window)
            val confirm = CONFIRM_RE.find(window)
            val syncStop = SYNC_STOP_RE.find(window)?.groupValues?.get(1)?.toDoubleOrNull()
            out[key] = UnitDef(
                labelZh = zh,
                labelEn = en,
                palette = hexes,
                heroJa = hero?.groupValues?.get(1)?.let(::unescapeJs),
                heroEn = hero?.groupValues?.get(2)?.let(::unescapeJs),
                kanji = KANJI_RE.find(window)?.groupValues?.get(1)?.let(::unescapeJs),
                bootJa = boot?.groupValues?.get(1)?.let(::unescapeJs),
                bootEn = boot?.groupValues?.get(2)?.let(::unescapeJs),
                bootVoice = boot?.groupValues?.get(3)?.let(::unescapeJs),
                confirmJa = confirm?.groupValues?.get(1)?.let(::unescapeJs),
                confirmEn = confirm?.groupValues?.get(2)?.let(::unescapeJs),
                confirmVoice = confirm?.groupValues?.get(3)?.let(::unescapeJs),
                syncStop = syncStop,
            )
        }
        return out
    }

    /** JS 源码里的 `\uXXXX` / `\xXX` 转字符（label/hero/title 都是转义形态）。 */
    private fun unescapeJs(s: String): String =
        JS_UNICODE_RE.replace(s) { m -> m.groupValues[1].toInt(16).toChar().toString() }
            .let { r -> JS_HEX_ESC_RE.replace(r) { m -> m.groupValues[1].toInt(16).toChar().toString() } }

    /**
     * Q1 同款配色替换（纯函数可单测）：把 SVG 里的默认 hex 换成该皮肤的单位配色。
     * 没有默认映射 / 皮肤没有色板 → 原样返回。hex 定长 token，字符串级替换即安全。
     */
    fun applyPalette(svg: String, skin: Skin, defaultHexes: Map<String, String>): String {
        if (defaultHexes.isEmpty() || skin.palette.isEmpty()) return svg
        var out = svg
        for ((semantic, defaultHex) in defaultHexes) {
            val target = skin.palette[semantic] ?: continue
            if (target.equals(defaultHex, ignoreCase = true)) continue
            out = out.replace(defaultHex, target, ignoreCase = true)
        }
        return out
    }
}
