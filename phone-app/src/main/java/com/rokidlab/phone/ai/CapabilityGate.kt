package com.rokidlab.phone.ai

/**
 * 能力产物入库前的三道**硬门控**（对齐 SkillOpt / Voyager 的"验证门"）。
 *
 * ## 为什么必须是硬拒绝
 * 手动装技能时 [SkillMarkdown.checkUnsafeRefs] 只 `Log.w` —— 因为"用户自己装、自己负责"。
 * 自动提炼完全不同：产物是**模型照着执行的持久文本**，引用了不存在的工具，下轮 load 出来
 * 必然失败；夹带外部正文里的指令，等于让网页作者写入持久指令（LessonTextTest 当年钉死的坑）。
 * 所以自动路径上这三道门任一不过就**整条丢弃**，不落盘、不注册。
 *
 * 三道门：
 * 1. [format]：parse + 必填 + 长度 + 参数名形状（能力名须能当文件名/工具名）。
 * 2. [unsafeRefs]：正文引用的动作必须在受管工具白名单内，否则拒绝。
 * 3. [dedup]：同名已存在时跳过（不静默覆盖用户/上一版改过的内容）。
 *
 * 另有第四道 **[promote]**（晋级门，2026-12-18）：同名**自动产物**再次炼出时不再一律拒，
 * 而是按"现版质量样本"决定能不能覆盖成 v2 —— 否则版本链永远只有 v1，P3 的回滚没有对象。
 * 内容门（格式 + 越权）单独抽成 [checkContent]，供 forge 在走晋级时复用。
 *
 * 全部是纯函数（只吃字符串与集合），可单测，不依赖 Context。
 */
internal object CapabilityGate {

    /** 门控结论：通过或带的拒绝原因（原因直接回给模型，让它有机会改对重试） */
    data class Verdict(val ok: Boolean, val reason: String = "") {
        companion object {
            fun pass() = Verdict(true)
            fun reject(why: String) = Verdict(false, why)
        }
    }

    /** 名字是否可作文件名/工具名：中英文、数字、下划线、连字符，不含空格与标点 */
    private val NAME_RE = Regex("^[A-Za-z0-9_\\u4e00-\\u9fff-]+$")
    /**
     * 工作流模板名的形状：它只是展示名 / apply_workflow_template 的参数（不是文件名），
     * 允许空格——英文界面下的功能名自然写作 "Phone Status Check"（2026-12-18）。
     * 其余规则同 [NAME_RE]：不能有其它标点，首字符不能是空格。
     */
    private val WORKFLOW_NAME_RE = Regex("^[A-Za-z0-9_\\u4e00-\\u9fff][A-Za-z0-9_\\u4e00-\\u9fff -]*$")
    /** 参数名是否合法 snake/驼峰标识符（会进 JSON schema 的 properties key） */
    private val PARAM_RE = Regex("^[A-Za-z][A-Za-z0-9_]{0,39}$")

    /**
     * SKILL 名字规范化（纯函数，可单测）：[SkillMarkdown.validateName] 只认
     * `^[a-z][a-z0-9-]{1,31}$`（小写字母/数字/连字符，字母开头），而模型提炼出的名字
     * 常是驼峰（PhoneStatusAndTimeCheck）或中文（天气播报）——2026-12-18 真机踩过：
     * 技能"炼成了"但装不上，`installFromMarkdown` 校验名字失败，面板里还看不见（假成功）。
     * 这里把名字归一化成合法 slug：驼峰转连字符、全转小写、非法字符变 '-'；
     * 归一化后仍不合法（纯中文/过短）则用确定性短哈希兜底（`skill-xxxxxxxx`），
     * 保证同源名字每次都得到同一个 slug（晋级/去重才稳定）。
     */
    internal fun normalizeSkillName(raw: String): String {
        val s = raw.trim()
        if (SkillMarkdown.validateName(s) == null) return s
        val sb = StringBuilder()
        for (i in s.indices) {
            val ch = s[i]
            when {
                ch.isUpperCase() -> {
                    val prev = s.getOrNull(i - 1)
                    val next = s.getOrNull(i + 1)
                    val boundary = i > 0 && prev != null && (
                        prev.isLowerCase() || prev.isDigit() ||
                            (prev.isUpperCase() && next != null && next.isLowerCase())
                        )
                    if (boundary) sb.append('-')
                    sb.append(ch.lowercaseChar())
                }
                ch.isLowerCase() || ch.isDigit() -> if (ch.code < 128) sb.append(ch)
                ch == '-' || ch == '_' || ch == ' ' || ch == '.' -> sb.append('-')
                else -> Unit // 非 ASCII（中文等）不参与 slug
            }
        }
        var slug = sb.toString().replace(Regex("-+"), "-").trim('-').lowercase()
        if (slug.length > 32) slug = slug.take(32).trimEnd('-')
        if (slug.isNotEmpty() && !slug[0].isLetter()) slug = "s-$slug"
        if (slug.length < 2) {
            val h = Integer.toHexString(s.hashCode()).trimStart('-').take(8).padStart(8, '0')
            slug = "skill-$h"
        }
        // 兜底后再过一遍规则；万一仍不合法（极罕见）直接回退纯哈希
        if (SkillMarkdown.validateName(slug) != null) {
            val h = Integer.toHexString(s.hashCode()).trimStart('-').take(8).padStart(8, '0')
            slug = "skill-$h"
        }
        return slug
    }

    /**
     * 工作流「同名不同功能」判定（纯函数，可单测）：名字变短成「手机状态速览」这类功能名后，
     * 不同功能撞名的概率上升；同名但步骤内容明显不是一回事时不应走晋级覆盖/被拒，而应另起名另存
     * （2026-12-18 用户拍板的 B 方案）。
     *
     * 判据：把两边的步骤标题各自切成**字符二元组集合**（去空白、转小写），算 Jaccard 相似度
     * ≥ [threshold] 视为同一功能（"获取当前时间"/"查询当前时间"这类措辞微调相似度高；
     * "查天气"与"查日程"这类不同动作相似度低）。任一方为空 ⇒ false（判不同）。
     */
    fun sameWorkflowFunction(
        existing: List<WorkflowTemplateStore.Step>,
        candidate: List<WorkflowTemplateStore.Step>,
        threshold: Double = SAME_WORKFLOW_JACCARD,
    ): Boolean {
        if (existing.isEmpty() || candidate.isEmpty()) return false
        val a = bigramsOf(existing.map { it.title })
        val b = bigramsOf(candidate.map { it.title })
        if (a.isEmpty() || b.isEmpty()) return false
        val inter = a.count { it in b }
        val union = a.size + b.size - inter
        if (union == 0) return false
        return inter.toDouble() / union >= threshold
    }

    private fun bigramsOf(titles: List<String>): Set<String> {
        val out = HashSet<String>()
        titles.forEach { raw ->
            val t = raw.replace(Regex("\\s+"), "").lowercase()
            if (t.length < 2) {
                if (t.isNotEmpty()) out.add(t)
            } else {
                for (i in 0 until t.length - 1) out.add(t.substring(i, i + 2))
            }
        }
        return out
    }

    /**
     * 同名不同功能时另起一个可用名（纯函数，可单测）：在 [base] 后试 `-2`、`-3`… 直到不在
     * [existing] 里为止；截断 base 保证总长 ≤ [CapabilityCandidate.MAX_NAME_CHARS]。
     * 99 个后缀都被占（极罕见）返回 null，由调用方拒掉本次提炼。
     */
    internal fun nextWorkflowName(
        base: String,
        existing: Set<String>,
        maxTries: Int = 99,
    ): String? {
        val trimmed = base.trim()
        if (trimmed.isEmpty() || trimmed !in existing) return trimmed.ifEmpty { null }
        for (n in 2..maxTries) {
            val suffix = "-$n"
            val head = trimmed.take((CapabilityCandidate.MAX_NAME_CHARS - suffix.length).coerceAtLeast(1)).trimEnd('-')
            val cand = head + suffix
            if (cand !in existing) return cand
        }
        return null
    }

    /** 判定两条工作流是否同一功能的 Jaccard 阈值（步骤标题字符二元组） */
    const val SAME_WORKFLOW_JACCARD = 0.35

    /** ① 格式门：字段非空、长度受限、名字/参数名形状合法 */
    fun format(c: CapabilityCandidate): Verdict {
        val name = c.name.trim()
        if (name.isEmpty()) return Verdict.reject("能力名为空，请给一个一眼能认出的名字。")
        if (name.length > CapabilityCandidate.MAX_NAME_CHARS) {
            return Verdict.reject("能力名太长（上限 ${CapabilityCandidate.MAX_NAME_CHARS} 字符）。")
        }
        val nameRe = if (c.kind == CapabilityCandidate.Kind.WORKFLOW) WORKFLOW_NAME_RE else NAME_RE
        if (!nameRe.matches(name)) {
            return Verdict.reject(
                if (c.kind == CapabilityCandidate.Kind.WORKFLOW) {
                    "工作流名只能含中英文、数字、下划线、短横线（可有空格），不含其它标点：$name"
                } else {
                    "能力名只能含中英文、数字、下划线、短横线（不含空格与标点）：$name"
                }
            )
        }
        if (c.description.isBlank()) return Verdict.reject("缺少 description（一句话说明何时使用）。")
        if (c.description.length > CapabilityCandidate.MAX_DESC_CHARS) {
            return Verdict.reject("description 太长（上限 ${CapabilityCandidate.MAX_DESC_CHARS} 字符）。")
        }
        if (c.body.isBlank()) return Verdict.reject("正文为空，没有可固化的步骤或脚本。")
        if (c.body.length > CapabilityCandidate.MAX_BODY_CHARS) {
            return Verdict.reject("正文太长（${c.body.length} > ${CapabilityCandidate.MAX_BODY_CHARS} 字符），请精简。")
        }
        if (c.kind == CapabilityCandidate.Kind.TOOL) {
            if (c.params.size > CapabilityCandidate.MAX_PARAMS) {
                return Verdict.reject("参数过多（上限 ${CapabilityCandidate.MAX_PARAMS} 个）。")
            }
            val bad = c.params.firstOrNull { !PARAM_RE.matches(it) }
            if (bad != null) {
                return Verdict.reject("参数名「$bad」不合法：须字母开头、只含字母数字下划线（≤40 字符）。")
            }
            if (c.params.toSet().size != c.params.size) {
                return Verdict.reject("参数名重复，请检查。")
            }
        }
        if (c.kind == CapabilityCandidate.Kind.WORKFLOW) {
            if (c.steps.size < WorkflowTemplateStore.MIN_STEPS || c.steps.size > WorkflowTemplateStore.MAX_STEPS) {
                return Verdict.reject(
                    "工作流步骤数须在 ${WorkflowTemplateStore.MIN_STEPS}~${WorkflowTemplateStore.MAX_STEPS} 之间（当前 ${c.steps.size}）。"
                )
            }
            c.steps.forEachIndexed { i, s ->
                if (s.title.trim().isEmpty()) return Verdict.reject("第 ${i + 1} 步缺标题。")
                if (s.title.length > WorkflowTemplateStore.MAX_TITLE_CHARS) {
                    return Verdict.reject("第 ${i + 1} 步标题过长（上限 ${WorkflowTemplateStore.MAX_TITLE_CHARS} 字）。")
                }
                // 解析阶段已经丢掉非法依赖；这里再守一次"只允许指向更早步骤"
                if (s.dependsOn.any { it !in 0 until i }) {
                    return Verdict.reject("第 ${i + 1} 步的依赖下标不合法（只能依赖更早的步骤）。")
                }
            }
        }
        return Verdict.pass()
    }

    /**
     * ② 越权门：正文里"调用 xxx / xxx()"形式的动作名必须都在受管工具白名单内。
     *
     * 白名单调用方传入 [knownToolNames]（= [PseudoTools.knownToolNames]，真实工具∪伪工具的唯一产地），
     * 避免这里另存一份而漂移。技能正文才做此检查——脚本正文里是命令与函数名，套用会误报。
     */
    fun unsafeRefs(body: String, knownToolNames: Set<String>): Verdict {
        val unsafe = SkillMarkdown.checkUnsafeRefs(body, knownToolNames)
        if (unsafe.isNotEmpty()) {
            return Verdict.reject(
                "正文引用了未注册的动作：${unsafe.joinToString("、")}。" +
                    "下轮按这份产物执行会失败，请只引用真实存在的工具名后重试。",
            )
        }
        return Verdict.pass()
    }

    /** ③ 去重门：同名已存在则跳过，避免静默覆盖用户手改过的内容 */
    fun dedup(name: String, existingNames: Set<String>): Verdict {
        if (name.trim() in existingNames) {
            return Verdict.reject("同名「${name.trim()}」已存在。为避免覆盖你改过的内容，本次跳过；如需更新请先删除旧的。")
        }
        return Verdict.pass()
    }

    /**
     * 内容门（格式 + 越权），**不查重名**。
     * 供 [com.rokidlab.phone.ai.CapabilityForge] 在同名自动产物走晋级判断前复用——
     * 格式/越权是硬门（任何情况都拒），重名则由 [promote] 按质量样本分情况处理。
     */
    fun checkContent(c: CapabilityCandidate, knownToolNames: Set<String>): Verdict {
        format(c).let { if (!it.ok) return it }
        if (c.kind == CapabilityCandidate.Kind.SKILL) {
            // 技能名要当目录名落盘，必须满足 SkillMarkdown 自己的名字规则（门里先拦，
            // 别等 installFromMarkdown 失败才发现——那会变成"日志说炼成了、实际没装"）
            SkillMarkdown.validateName(c.name)?.let { return Verdict.reject(it) }
            unsafeRefs(c.body, knownToolNames).let { if (!it.ok) return it }
        }
        return Verdict.pass()
    }

    /**
     * 顺序执行三道门。skill 做越权检查，tool 跳过（脚本正文是命令，非工具引用）。
     * [existingNames] 为该产物类型的现存名字集合。
     */
    fun checkAll(
        c: CapabilityCandidate,
        knownToolNames: Set<String>,
        existingNames: Set<String>,
    ): Verdict {
        checkContent(c, knownToolNames).let { if (!it.ok) return it }
        dedup(c.name, existingNames).let { if (!it.ok) return it }
        return Verdict.pass()
    }

    /**
     * ④ 晋级门（纯函数，2026-12-18）：同名**自动产物**再次炼出时，这一版能不能覆盖成 v2。
     *
     * 为什么不能"同名就一律覆盖"：现版可能是跑得挺稳的；拿一个还没验证过的新候选换掉它，
     * 等于用未知换已知。为什么也不能"同名就一律拒"：那样版本链永远只有 v1，P3 的
     * 自动回滚（对比"某版本提交前后"质量）永远等不到 `versions.size >= 2`，整条度量闭环空转。
     *
     * 判据（只修"确实偏弱"的现版，且只能动自动产物）：
     * - [isAuto] == false（内置/用户手动装的技能，或非自动来源）→ 永不覆盖；
     * - [identical]（新候选与现版内容一致）→ 无需覆盖（幂等，不占版本）；
     * - 现版提交后样本数 < [minSamples] → "不知道它好不好"，不拿未知换未知；
     * - 现版均分 ≥ [PROMOTE_QUALITY_FLOOR] → 现版良好，不动；
     * - 现版偏弱（均分 < 门槛）→ 放行覆盖（版本链 +1，旧版留档，回滚第一次有对象）。
     */
    fun promote(
        name: String,
        isAuto: Boolean,
        identical: Boolean,
        avgAfter: Double,
        nAfter: Int,
        minSamples: Int = CapabilityExperiment.MIN_AFTER,
    ): Verdict {
        if (!isAuto) {
            return Verdict.reject(
                "同名「${name.trim()}」已存在，且不是自动炼出的产物（内置或手动安装）。" +
                    "为避免覆盖你改过的内容，本次跳过；如需更新请先在设置里删除旧的。"
            )
        }
        if (identical) {
            return Verdict.reject("同名「${name.trim()}」已存在且内容与现版一致，无需重复覆盖。")
        }
        if (nAfter < minSamples) {
            return Verdict.reject(
                "同名「${name.trim()}」已存在，但现版使用样本不足（$nAfter/$minSamples），" +
                    "暂时无法判断它好不好，本次不覆盖；等它跑几轮再试。"
            )
        }
        if (avgAfter >= PROMOTE_QUALITY_FLOOR) {
            return Verdict.reject(
                "同名「${name.trim()}」已存在且质量良好（均分 ${String.format(java.util.Locale.US, "%.1f", avgAfter)}），" +
                    "这次不覆盖；避免用未验证的新候选替换稳定版本。"
            )
        }
        return Verdict.pass()
    }

    /** 现版质量均分低于该值才允许被同名新候选晋级覆盖（满分 100 的 10 分容差） */
    const val PROMOTE_QUALITY_FLOOR = 90.0
}
