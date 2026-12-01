package com.rokidlab.phone.ai.dsh

/**
 * DSH 版本契约判定 —— A0「证据与版本适配层」核心（2026-11-24）。
 *
 * ## 为什么需要它
 * [DshPluginIndex.Version.enginesDsh] 已经从插件市场索引解析出来，但 Lab 全仓**零消费**：
 * 插件中心把不兼容当前 DSH 契约版本的插件也当可装推荐。而 [DshPluginIndex.recommended]
 * 的注释明确写着「只做版本比较，不判 engines.dsh 兼容性」——两套语义不能混。
 * 本对象补上这块：按官方 `engines.dsh` 契约判定「插件声明的运行版本区间是否容纳 Lab 对齐的基线」。
 *
 * ## 权威依据（官方源码，非反推）
 * - `packages/boot/app-boot/src/plugin-compatibility.ts:51-53`：
 *   `satisfies = range.trim() !== '' && semver.satisfies(runtime, range, { includePrerelease: true })`
 * - 同文件 `:55-73`：own `engines.dsh` 单独决定并忽略 peerDependencies；空/非法/`workspace:` 全拒。
 * - `packages/preset/agent-preset/skills/dsh-doc/references/dsh-version.md:5,11`：
 *   `^0.2.2` 拒 `0.2.2-alpha.2`，`^0.2.2-alpha.2` 接受；prerelease 参与匹配。
 *
 * ## 证据纪律（对应报告 §7.1 三级）
 * [Evidence] 标注每条判定所依据的证据级别。Lab 是模拟宿主、没有真实 DSH runtime，
 * 所以基线只能是**静态契约级**——这是事实，不是偷懒；不能把它伪装成运行时探查。
 * 无法解析的 range 落到 [Verdict.Unverified] 而非静默当作兼容（反向不变式：判不出来≠通过）。
 *
 * ## 范围
 * 实现 npm semver range 的常用子集：`^` / `~` / `>= > <= < =` / 裸版本 / `*` `x` `1.x`
 * `0.1.x` 通配 / 空格 AND / `||` OR，版本含 prerelease（`+build` 忽略，符合 semver spec）。
 * 连字符区间等更冷门的语法不在子集内 → [Verdict.Unverified]（保守拒绝，不误放行）。
 * 纯逻辑、零 Android 依赖，可 JVM 单测。
 */
internal object DshVersionCompat {

    /** 证据级别，对齐官方 dsh-doc 的三级事实查找顺序。 */
    enum class Evidence {
        /** `cordis_inspect` 运行时探查得到的精确值——Lab 无 DSH runtime，当前不会产生。 */
        RUNTIME_PROBE,
        /** 官方源码 / 已安装文档里的静态契约——Lab 基线属于这一级。 */
        STATIC_CONTRACT,
        /** 两者都拿不到：结果不可信，UI 必须显式标注「未验证」。 */
        UNVERIFIED,
    }

    /**
     * Lab 兼容层对齐的 DSH 基线版本。取自官方仓 HEAD `package.json`
     * （`deepseek-ai/deepseek-harness` @ `4b399c39`，version `0.2.3-alpha.2`）。
     * ⚠️ 上游明示开发者预览阶段会有破坏兼容变更——升级兼容层时必须同步更新此值并重跑判据测试。
     */
    data class Baseline(val version: String, val evidence: Evidence, val source: String)

    @JvmField
    val LAB_BASELINE = Baseline(
        version = "0.2.3-alpha.2",
        evidence = Evidence.STATIC_CONTRACT,
        source = "deepseek-ai/deepseek-harness package.json @ 4b399c39",
    )

    /** 判定结果。[Unverified] 与 [Incompatible] 分开：前者是「能力不足」，后者是「明确不匹配」。 */
    sealed interface Verdict {
        data object Compatible : Verdict
        data class Incompatible(val range: String, val runtime: String, val reason: String) : Verdict
        data class Unverified(val range: String, val reason: String) : Verdict
    }

    /**
     * 判定 `engines.dsh` 区间是否容纳 [runtime]。
     * - `null`（无声明）→ 任意版本兼容（官方：无 engines 且无 peer 声明则任意版本加载）；
     * - 空串 / `workspace:` / 无法解析 → 不兼容，且判不出来的落 [Verdict.Unverified]。
     */
    fun check(enginesDsh: String?, runtime: String = LAB_BASELINE.version): Verdict {
        // 官方 evaluatePluginCompatibility 在入口就 runtimeVersionOf(runtime) 校验——
        // 非法 runtime 无论 engines 声明如何都不能判兼容（尤其不能让「无声明」变成万能通过）。
        if (parseVer(runtime) == null) {
            return Verdict.Incompatible(enginesDsh ?: "(none)", runtime, "invalid runtime semantic version")
        }
        if (enginesDsh == null) return Verdict.Compatible
        val range = enginesDsh.trim()
        if (range.isEmpty()) {
            return Verdict.Incompatible(enginesDsh, runtime, "empty engines.dsh rejects every version")
        }
        if (range.startsWith("workspace:")) {
            // 官方：workspace: 只对 peerDependencies 的 @deepseek-ai/dsh* 有效；engines.dsh 里一律 unmet。
            return Verdict.Incompatible(enginesDsh, runtime, "workspace: range in engines.dsh rejects every version")
        }
        val parsed = parseRange(range) ?: return Verdict.Unverified(
            enginesDsh, "range syntax not in supported subset (^ ~ >= > <= < = bare, AND/OR)",
        )
        return if (parsed.matches(runtime)) {
            Verdict.Compatible
        } else {
            Verdict.Incompatible(enginesDsh, runtime, "runtime $runtime not in range $range")
        }
    }

    /** 布尔便捷入口，语义 = [check] 返回 [Verdict.Compatible]。 */
    fun satisfies(enginesDsh: String?, runtime: String = LAB_BASELINE.version): Boolean =
        check(enginesDsh, runtime) is Verdict.Compatible

    // ───────────────────── SemVer 子集实现 ─────────────────────

    /** 解析后的版本：三段核心 + prerelease 标识列表；build metadata 按规范忽略。 */
    private data class Ver(
        val major: Int, val minor: Int, val patch: Int, val pre: List<String>,
    ) {
        val isPre: Boolean get() = pre.isNotEmpty()
    }

    private val VER_RE = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")

    private fun parseVer(raw: String): Ver? {
        val m = VER_RE.matchEntire(raw.trim()) ?: return null
        val core = IntArray(3) { 0 }
        for (i in 0..2) core[i] = m.groupValues[i + 1].toIntOrNull() ?: return null
        val pre = m.groupValues[4]
        val ids = if (pre.isEmpty()) emptyList() else pre.split('.')
        // semver 规范：prerelease 标识符只能含 [0-9A-Za-z-]，且纯数字段不得有前导零。
        if (ids.any { it.isEmpty() || !it.all { c -> c.isDigit() || c == '-' || c in 'a'..'z' || c in 'A'..'Z' } }) return null
        if (ids.any { it.length > 1 && it[0] == '0' && it.all(Char::isDigit) }) return null
        return Ver(core[0], core[1], core[2], ids)
    }

    /** semver spec 11：核心段数值比；无 pre > 有 pre；pre 逐段（数字 < 非数字、数值/字典序、短 < 长）。 */
    private fun compare(a: Ver, b: Ver): Int {
        compareValues(a.major, b.major).let { if (it != 0) return it }
        compareValues(a.minor, b.minor).let { if (it != 0) return it }
        compareValues(a.patch, b.patch).let { if (it != 0) return it }
        if (!a.isPre && !b.isPre) return 0
        if (!a.isPre) return 1
        if (!b.isPre) return -1
        for (i in 0 until minOf(a.pre.size, b.pre.size)) {
            val c = compareId(a.pre[i], b.pre[i])
            if (c != 0) return c
        }
        return compareValues(a.pre.size, b.pre.size)
    }

    private fun compareId(a: String, b: String): Int {
        val an = a.toLongOrNull()
        val bn = b.toLongOrNull()
        return when {
            an != null && bn != null -> an.compareTo(bn)
            an != null -> -1 // 数字标识符优先级低于非数字
            bn != null -> 1
            else -> a.compareTo(b) // ASCII 字典序
        }
    }

    /** 一个 comparator：运算符 + 上界版本（caret/tilde 展开成 [lower, upper) 两个）。 */
    private data class Cmp(val op: String, val v: Ver)

    private data class RangeSet(val cmps: List<Cmp>) {
        fun matches(runtimeRaw: String): Boolean {
            val rt = parseVer(runtimeRaw) ?: return false
            return cmps.all { c ->
                val cmp = compare(rt, c.v)
                when (c.op) {
                    ">=" -> cmp >= 0
                    ">" -> cmp > 0
                    "<=" -> cmp <= 0
                    "<" -> cmp < 0
                    else -> cmp == 0 // "=" / 裸版本
                }
            }
        }
    }

    private data class RangeExpr(val sets: List<RangeSet>) {
        fun matches(runtime: String): Boolean = sets.any { it.matches(runtime) }
    }

    private val CMP_RE = Regex("""^(>=|<=|>|<|=|\^|~)?\s*(\S+)$""")
    /** npm semver 通配：`*` / `x` 全匹配；`1.x` → [1.0.0,2.0.0)；`0.1.x` → [0.1.0,0.2.0)。 */
    private val WILD_MAJOR = Regex("""^(\d+)\.[xX*]$""")
    private val WILD_MINOR = Regex("""^(\d+)\.(\d+)\.[xX*]$""")

    /**
     * 解析 range 为 OR-of-AND。任一 token 无法解析 → null（→ [Verdict.Unverified]）。
     * caret/tilde 展开遵守 npm 规则：最左非零位决定上界，`^0.2.2-alpha.2` → `[0.2.2-alpha.2, 0.3.0)`。
     */
    private fun parseRange(range: String): RangeExpr? {
        val sets = ArrayList<RangeSet>()
        for (part in range.split("||")) {
            val cmps = ArrayList<Cmp>()
            for (token in part.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }) {
                // 裸通配（官方 spec: `*` / `0.1.x` 都是合法且接受的 range）；带运算符的通配仍归 Unverified。
                // ⚠️ 不用 `let{}+continue`：let 是 inline lambda，Kotlin 禁在其中 continue（实验特性）。
                val wildMajor = WILD_MAJOR.matchEntire(token)
                val wildMinor = WILD_MINOR.matchEntire(token)
                when {
                    token == "*" || token == "x" || token == "X" ->
                        cmps += Cmp(">=", Ver(0, 0, 0, emptyList()))
                    wildMajor != null -> {
                        val major = wildMajor.groupValues[1].toIntOrNull() ?: return null
                        cmps += Cmp(">=", Ver(major, 0, 0, emptyList()))
                        cmps += Cmp("<", Ver(major + 1, 0, 0, emptyList()))
                    }
                    wildMinor != null -> {
                        val major = wildMinor.groupValues[1].toIntOrNull() ?: return null
                        val minor = wildMinor.groupValues[2].toIntOrNull() ?: return null
                        cmps += Cmp(">=", Ver(major, minor, 0, emptyList()))
                        cmps += Cmp("<", Ver(major, minor + 1, 0, emptyList()))
                    }
                    else -> {
                        val m = CMP_RE.matchEntire(token) ?: return null
                        val v = parseVer(m.groupValues[2]) ?: return null
                        when (m.groupValues[1]) {
                            "^" -> {
                                cmps += Cmp(">=", v)
                                cmps += Cmp("<", caretUpper(v))
                            }
                            "~" -> {
                                cmps += Cmp(">=", v)
                                cmps += Cmp("<", Ver(v.major, v.minor + 1, 0, emptyList()))
                            }
                            "", "=" -> cmps += Cmp("=", v)
                            else -> cmps += Cmp(m.groupValues[1], v)
                        }
                    }
                }
            }
            if (cmps.isEmpty()) return null
            sets += RangeSet(cmps)
        }
        return if (sets.isEmpty()) null else RangeExpr(sets)
    }

    /** caret 上界：major>0 → 下个 major；否则 minor>0 → 下个 minor；否则下个 patch。 */
    private fun caretUpper(v: Ver): Ver = when {
        v.major > 0 -> Ver(v.major + 1, 0, 0, emptyList())
        v.minor > 0 -> Ver(0, v.minor + 1, 0, emptyList())
        else -> Ver(0, 0, v.patch + 1, emptyList())
    }
}
