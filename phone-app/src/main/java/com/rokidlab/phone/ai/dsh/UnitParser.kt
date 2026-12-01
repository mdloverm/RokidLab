package com.rokidlab.phone.ai.dsh

import org.json.JSONArray
import org.json.JSONObject

/**
 * cinema bundle 的 unit 数据提取器（2026-11-24，原版开机动画通道）：
 * 从主题包自带的 `lib/client.cinema.js`（esbuild 自包含 bundle，内联了 src/shared/units.js 副本）
 * 里**静态提取**每个 unit 的完整数据（palette/script/confirm/final/title/gate/syncStop…），
 * 落盘为 unit.json，供 WebView 壳喂给主题自己的 mount()。
 *
 * 🚨 边界（与 SkinTableParser 同一条诚实边界）：只对源码做**正则文本扫描 + 括号配平**，
 * 不执行任何 JS。bundle 日文全部是 `\uXXXX` 转义形态，统一 unescape。
 * minify 变量名不可依赖——引用共享常量的键（script/gate/final 常见形态 `gate:Tc`）
 * 做一层「变量名 → 赋值字面量」解析；每一步容错，拿不到就如实返回 null →
 * 不启用原版动画通道（回落原生开机动画），不影响任何现有功能。
 *
 * bundle 实证形态（v0.3.0 解包核对）：
 * ```
 * ,Tc=Object.freeze({ja:"\u63A5\u7D9A\u5F85\u6A5F",en:"ENTRY PLUG \u2014 STANDBY"})
 * ,Ah={id:"02",themeId:"eva-02",label:{zh:"\u5F10\u53F7\u673A",en:"Unit-02"},kanji:"\u5F10\u53F7\u6A5F",
 *      kanjiNumber:"\u5F10",nameEn:"EVANGELION UNIT-02",designation:"PRODUCTION MODEL",
 *      pilotRole:"SECOND CHILDREN",palette:{bg:"#0b090a",...},...script:Qx,...,confirm:{id:"confirm",...},
 *      final:Tv,title:{id:"title",...},gate:Tc,hero:{ja:"...",en:"..."},syncStop:99.2,voiceName:"..."}
 * ```
 */
internal object UnitParser {

    /** cinema bundle 单文件解析天花板（实测 629KB，留余量） */
    const val MAX_BUNDLE_BYTES = 2 * 1024 * 1024

    /** 最多提取多少个 unit（防御病态包） */
    private const val MAX_UNITS = 8

    /** unit 对象起点：`{id:"02",themeId:"...",label:{`（minify 后键序稳定） */
    private val UNIT_START_RE = Regex("\\{id:\"(\\d{1,2})\",themeId:\"[^\"]*\",label:\\{")

    private val KANJI_RE = strFieldRe("kanji")
    private val KANJI_NUMBER_RE = strFieldRe("kanjiNumber")
    private val NAME_EN_RE = strFieldRe("nameEn")
    private val DESIGNATION_RE = strFieldRe("designation")
    private val PILOT_ROLE_RE = strFieldRe("pilotRole")
    private val LABEL_ZH_RE = Regex("label:\\{zh:\"((?:\\\\.|[^\"\\\\])*)\"")
    private val LABEL_EN_RE = Regex("label:\\{zh:\"(?:\\\\.|[^\"\\\\])*\",en:\"((?:\\\\.|[^\"\\\\])*)\"")
    private val HERO_RE = Regex("hero:\\{ja:\"((?:\\\\.|[^\"\\\\])*)\",en:\"((?:\\\\.|[^\"\\\\])*)\"\\}")
    private val SYNC_STOP_RE = Regex("syncStop:([\\d.]+)")
    private val PALETTE_PAIR_RE = Regex("([A-Za-z]\\w*):\"(#[0-9a-fA-F]{3,8})\"")
    /** client.js 平铺语言表里的 cinema 文案键（gateHint/skip/skipHint/confirm） */
    private val CINEMA_STR_RE = Regex("\"cinema\\.(gateHint|skip|skipHint|confirm)\":\"((?:\\\\.|[^\"\\\\])*)\"")
    private val SCRIPT_ITEM_RE = Regex(
        "\\{id:\"(\\w+)\",t:([\\d.]+),ja:\"((?:\\\\.|[^\"\\\\])*)\",en:\"((?:\\\\.|[^\"\\\\])*)\"" +
            "(?:,voice:\"((?:\\\\.|[^\"\\\\])*)\")?",
    )
    private val VAR_REF_RE = Regex("^[A-Za-z_$]\\w*$")

    /** `key:"值"`（键前有 `{` 或 `,`，避免子串误命中） */
    private fun strFieldRe(key: String) =
        Regex("[,{]\\s*${key}:\"((?:\\\\.|[^\"\\\\])*)\"")

    /**
     * 构建壳需要的 unit.json：
     * ```
     * {"strings": {"zh": {gateHint,confirm,skip,skipHint}, "en": {...}},
     *  "units": [{id,kanji,kanjiNumber,nameEn,designation,pilotRole,label,palette,
     *             script[],confirm,final,title,gate,hero,syncStop}]}
     * ```
     * cinema bundle 缺失 / 解析不出任何 unit → null（不启用原版动画通道）。
     */
    fun buildUnitJson(cinemaJs: String, clientJs: String?): String? {
        val units = JSONArray()
        for (m in UNIT_START_RE.findAll(cinemaJs).take(MAX_UNITS)) {
            val literal = scanLiteral(cinemaJs, m.range.first) ?: continue
            parseUnit(literal, cinemaJs)?.let { units.put(it) }
        }
        // 14:19：unit 本体改由 boot.html 从 bundle 闭包自吐（真正按 DSH 数据走）。
        // 这里即使正则解析不出 unit 也返回含 strings 的 JSON——strings 是壳 UI 文案
        // （gateHint/skip/confirm），仍从 client.js 提取；返回 null 会让导入器误判
        // 「主题没带动画」而整条不启用。units 可为空，boot.html 会优先自吐。
        val root = JSONObject()
        root.put("strings", stringsTable(clientJs))
        root.put("units", units)
        return root.toString()
    }

    /**
     * cinema 界面文案（gate 提示/skip 按钮/确认按钮——壳的按钮文案，非动画本体数据）：
     * client.js 内嵌两张平铺语言表（minify 后 zh 表先、en 表后，键序恒定），
     * 每键第一个命中 → zh、第二个 → en；单语言包只有一组命中则只填 zh。逐键容错。
     */
    private fun stringsTable(clientJs: String?): JSONObject {
        val table = JSONObject()
        if (clientJs.isNullOrBlank()) return table
        val zh = JSONObject()
        val en = JSONObject()
        val seen = HashMap<String, Int>()
        for (m in CINEMA_STR_RE.findAll(clientJs)) {
            val key = m.groupValues[1]
            val n = seen[key] ?: 0
            seen[key] = n + 1
            val target = if (n == 0) zh else en
            if (!target.has(key)) target.put(key, unesc(m.groupValues[2]))
        }
        if (zh.length() > 0) table.put("zh", zh)
        if (en.length() > 0) table.put("en", en)
        return table
    }

    /** 单个 unit 字面量 → JSON（字段解析全部容错，拿不到的键不写） */
    private fun parseUnit(literal: String, src: String): JSONObject? {
        val o = JSONObject()
        val id = UNIT_START_RE.find(literal)?.groupValues?.get(1)
            ?: Regex("^\\{id:\"(\\d{1,2})\"").find(literal)?.groupValues?.get(1)
        o.put("id", id ?: return null)

        fun putStr(key: String, re: Regex) {
            re.find(literal)?.groupValues?.get(1)?.let { o.put(key, unesc(it)) }
        }
        putStr("kanji", KANJI_RE)
        putStr("kanjiNumber", KANJI_NUMBER_RE)
        putStr("nameEn", NAME_EN_RE)
        putStr("designation", DESIGNATION_RE)
        putStr("pilotRole", PILOT_ROLE_RE)
        LABEL_ZH_RE.find(literal)?.let { o.put("label", JSONObject().put("zh", unesc(it.groupValues[1]))) }
        LABEL_EN_RE.find(literal)?.groupValues?.get(1)?.let {
            o.optJSONObject("label")?.put("en", unesc(it)) ?: o.put("label", JSONObject().put("en", unesc(it)))
        }
        HERO_RE.find(literal)?.let {
            o.put("hero", JSONObject().put("ja", unesc(it.groupValues[1])).put("en", unesc(it.groupValues[2])))
        }
        SYNC_STOP_RE.find(literal)?.groupValues?.get(1)?.toDoubleOrNull()?.let { o.put("syncStop", it) }

        // palette：内联字面量 → 全量键值（HUD/3D 场景配色，原样）
        objectLiteral(literal, "palette")?.let { pal ->
            val p = JSONObject()
            for (m in PALETTE_PAIR_RE.findAll(pal)) p.put(m.groupValues[1], m.groupValues[2])
            if (p.length() > 0) o.put("palette", p)
        }

        // script / confirm / final / title / gate：内联字面量或共享常量变量引用
        o.put("script", scriptArray(literal, src) ?: return null)
        dialogObject(literal, src, "confirm")?.let { o.put("confirm", it) } ?: return null
        dialogObject(literal, src, "final")?.let { o.put("final", it) } ?: return null
        dialogObject(literal, src, "title")?.let { o.put("title", it) } ?: return null
        dialogObject(literal, src, "gate")?.let { o.put("gate", it) } ?: return null
        return o
    }

    /** `key:{...}` 内联字面量（不从变量引用解析）；regex 以 `{` 结尾，起点就是 range.last */
    private fun objectLiteral(literal: String, key: String): String? {
        val m = Regex("[,{]\\s*${Regex.escape(key)}:\\s*\\{").find(literal) ?: return null
        return scanLiteral(literal, m.range.last)
    }

    /** script 数组：`script:VAR`（或内联 `[...]`）→ 解析每项 {id,t,ja,en,voice} */
    private fun scriptArray(unitLiteral: String, src: String): JSONArray? {
        val arr = referredLiteral(unitLiteral, src, "script") ?: return null
        val items = JSONArray()
        for (m in SCRIPT_ITEM_RE.findAll(arr)) {
            val item = JSONObject()
                .put("id", m.groupValues[1])
                .put("t", m.groupValues[2].toDoubleOrNull() ?: 0.0)
                .put("ja", unesc(m.groupValues[3]))
                .put("en", unesc(m.groupValues[4]))
            if (m.groupValues[5].isNotEmpty()) item.put("voice", unesc(m.groupValues[5]))
            items.put(item)
        }
        return if (items.length() > 0) items else null
    }

    /** confirm/final/title/gate：内联字面量或变量引用 → {id?,ja,en,voice?} */
    private fun dialogObject(unitLiteral: String, src: String, key: String): JSONObject? {
        val lit = referredLiteral(unitLiteral, src, key) ?: return null
        val o = JSONObject()
        Regex("[,{]\\s*id:\"(\\w+)\"").find(lit)?.groupValues?.get(1)?.let { o.put("id", it) }
        val ja = Regex("ja:\"((?:\\\\.|[^\"\\\\])*)\"").find(lit)?.groupValues?.get(1)
        val en = Regex("en:\"((?:\\\\.|[^\"\\\\])*)\"").find(lit)?.groupValues?.get(1)
        if (ja == null || en == null) return null
        o.put("ja", unesc(ja)).put("en", unesc(en))
        Regex("voice:\"((?:\\\\.|[^\"\\\\])*)\"").find(lit)?.groupValues?.get(1)?.let { o.put("voice", unesc(it)) }
        return o
    }

    /**
     * 取 unit 字面量里 `key:` 的值字面量：值是 `{`/`[` 开头则直接括号配平取；
     * 是 minified 变量名（如 `gate:Tc`）→ 全文找 `Tc=`（或 `Object.freeze(` 后）的字面量。
     */
    private fun referredLiteral(unitLiteral: String, src: String, key: String): String? {
        val m = Regex("[,{]\\s*${Regex.escape(key)}:\\s*").find(unitLiteral) ?: return null
        val after = unitLiteral.substring(m.range.last + 1)
        val first = after.firstOrNull { !it.isWhitespace() } ?: return null
        val offset = after.indexOf(first)
        return when {
            first == '{' || first == '[' -> scanLiteral(unitLiteral, m.range.last + 1 + offset)
            VAR_REF_RE.matches(after.substring(offset).takeWhile { it.isLetterOrDigit() || it == '_' || it == '$' }) ->
                literalOfVar(src, after.substring(offset).takeWhile { it.isLetterOrDigit() || it == '_' || it == '$' })
            else -> null
        }
    }

    /** 全文定位 `NAME=`（含 `Object.freeze(` 包裹）后的对象/数组字面量 */
    private fun literalOfVar(src: String, name: String): String? {
        val m = Regex("[,{;\\s]${Regex.escape(name)}\\s*=\\s*").find(src) ?: return null
        var i = m.range.last + 1
        if (src.startsWith("Object.freeze(", i)) i += "Object.freeze(".length
        while (i < src.length && src[i].isWhitespace()) i++
        if (i >= src.length || (src[i] != '{' && src[i] != '[')) return null
        return scanLiteral(src, i)
    }

    /**
     * 从 [start]（指向 `{` 或 `[`）做括号配平扫描，返回完整字面量。
     * 字符串内的花括号/方括号不计深度，转义 `\x` 跳过下一字符。
     */
    private fun scanLiteral(src: String, start: Int): String? {
        if (start >= src.length) return null
        val open = src[start]
        val close = when (open) {
            '{' -> '}'
            '[' -> ']'
            else -> return null
        }
        var depth = 0
        var i = start
        var inStr = false
        while (i < src.length) {
            val c = src[i]
            if (inStr) {
                when (c) {
                    '\\' -> i++ // 跳过转义的下一个字符
                    '"' -> inStr = false
                }
            } else {
                when (c) {
                    '"' -> inStr = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return src.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    /** JS 字符串字面量反转义：\uXXXX / \xHH / \n / \t / \\" 等（值已按 `(?:\\.|[^"\\])*` 切出） */
    private fun unesc(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) {
                sb.append(c)
                i++
                continue
            }
            when (s[i + 1]) {
                'u' -> {
                    val end = minOf(i + 6, s.length)
                    sb.append(s.substring(i + 2, end).toIntOrNull(16)?.toChar() ?: ' ')
                    i = end
                }
                'x' -> {
                    val end = minOf(i + 4, s.length)
                    sb.append(s.substring(i + 2, end).toIntOrNull(16)?.toChar() ?: ' ')
                    i = end
                }
                'n' -> { sb.append('\n'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                else -> { sb.append(s[i + 1]); i += 2 }
            }
        }
        return sb.toString()
    }
}
