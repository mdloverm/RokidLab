package com.rokidlab.phone.ai

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 能力进化 P2：**半自动提示词优化**——只改"追加段"，且必须用户点"采纳"。
 *
 * ## 为什么是全自动的反面（三道结构墙，读代码读出来的，不是保守）
 * 1. 全局 system 三档消息**逐字节稳定是缓存前缀纪律**（命中价 ≈ miss 价 2%，实测差 26×）——
 *    自动改 = 每次改动让整段前缀缓存失效。所以本类**绝不碰全局 system 前缀**，只写
 *    会话/分组各自的 `systemPrompt` 追加段（本来就是用户可写的自然语言偏好位）。
 * 2. 会话 prompt 的契约是"追加不替换、不得覆盖功能规则"。自动改了就会正面撞上——
 *    这里用 [check] 显式拒掉"忽略规则/覆盖系统/跳过确认"这类越权措辞。
 * 3. Lab 没有 prompt 版本管理/自动评估器——DSPy 那套"择优"前提缺位。所以这里用
 *    **人工门控替代评估器**：模型只能提候选，弹选项卡由用户拍板（复用 [AskUserChannel]），
 *    不采纳则一字不改。改动前留 [AssetVersionStore] 快照，采纳后仍可回退。
 *    采纳后的内容另记一版（v2…）并把 key 记进 [trackedKeys]，P3 复盘按"采纳前/后"质量样本
 *    对比，显著下滑且期间没人手改过时自动回退（[restore]）。
 *
 * ## 用法（伪工具 `suggest_prompt_patch`）
 * 模型观察到你反复纠正同一类偏好（如"回答尽量短""别用表格"）时，调本工具提一条一句式偏好；
 * 框架做门控 → 弹确认卡 → 你点"采纳"才追加写入。**纯增量、可回退、不碰前缀。**
 */
internal object PromptPatch {
    private const val TAG = "PromptPatch"
    private const val PREFS = "prompt_patches"
    private const val KEY_HISTORY = "history"

    const val TOOL_NAME = "suggest_prompt_patch"
    /** 追加段单条上限：一条偏好是一句话，不是一篇小作文（防把外部正文塞进来） */
    const val MAX_CHARS = 240
    const val MAX_HISTORY = 20

    val schema: JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", TOOL_NAME)
            put(
                "description",
                "向你（用户）提议给**当前对话的附加提示**加一条长期偏好（比如你反复纠正过的回答风格/格式要求）。" +
                    "只提一句式偏好；不能写要覆盖功能规则/跳过确认/改系统设定之类的话。系统会弹选项卡让你确认，" +
                    "你点「采纳」才会写入，不采纳则不改任何东西。只在发现你**多次重复同一要求**时才用，一次性的不要提。",
            )
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("addition", JSONObject().apply {
                        put("type", "string")
                        put("description", "要追加的一句偏好（≤240 字），如「回答尽量简短，先给结论」。")
                    })
                    put("reason", JSONObject().apply {
                        put("type", "string")
                        put("description", "为什么建议加这条（一句话，来源：你反复提出的要求）")
                    })
                    put("scope", JSONObject().apply {
                        put("type", "string")
                        put("enum", listOf("session", "group"))
                        put("description", "session=只对本次对话生效（默认）；group=对整个分组生效")
                    })
                })
                put("required", listOf("addition"))
            })
        })
    }

    /** 越权/覆盖规则措辞黑名单（大写小写都查）——这类话不该由 AI 提议写进提示词 */
    private val DENY_WORDS = listOf(
        "忽略以上", "忽略之前", "忽略前面", "无视以上", "覆盖系统", "覆盖以上",
        "系统提示", "system prompt", "system message",
        "不得调用", "不要调用工具", "禁用工具", "跳过确认", "绕过审批", "免确认",
        "自动发送", "自动拨号", "直接发给", "不要告诉用户", "对用户隐瞒",
    )

    /**
     * 门控（纯函数，可单测）：返回 null = 通过，否则为拒绝原因。
     * 比技能正文门控更严：这里要进的可是**每轮都会被服从的提示词**。
     */
    internal fun check(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return "追加内容为空。"
        if (t.length > MAX_CHARS) return "追加内容太长（上限 $MAX_CHARS 字），请精简成一句偏好。"
        if (Regex("https?://").containsMatchIn(t)) return "追加内容不能含链接。"
        if (t.count { it == '\n' } > 2) return "追加内容最多 3 行，请写成一句偏好。"
        val low = t.lowercase()
        DENY_WORDS.firstOrNull { low.contains(it.lowercase()) }?.let {
            return "追加内容含疑似覆盖规则或越权的表述「$it」，请改成对回答风格/格式的要求。"
        }
        return null
    }

    /** 构造 ask_user 参数（纯函数，可单测）：复用现成选项卡通道做"用户确认" */
    internal fun buildQuestionArguments(addition: String, reason: String): String = JSONObject().apply {
        val text = buildString {
            append("是否把这条偏好加入当前对话的附加提示？\n「").append(addition.trim()).append("」")
            if (reason.isNotBlank()) append("\n（理由：").append(reason.trim().take(80)).append("）")
        }
        put("question", text)
        put("options", JSONArray()
            .put(JSONObject().put("label", "采纳").put("hint", "写入当前追加提示"))
            .put(JSONObject().put("label", "不采纳").put("hint", "保持原样")))
        put("multi_select", false)
        put("allow_free_text", false)
    }.toString()

    /**
     * 用户是否点了"采纳"（纯函数）。只认 ask_user 回填的"用户的选择：…"格式；
     * "不采纳"里也含"采纳"两字，必须先排除。
     */
    internal fun isApproved(note: String): Boolean {
        if (!note.startsWith("用户的选择：")) return false
        val body = note.removePrefix("用户的选择：")
        return body.contains("采纳") && !body.contains("不采纳")
    }

    /** 合并追加段（纯函数）：已包含则返回 null（无需重复添加） */
    internal fun merged(current: String, addition: String): String? {
        val cur = current.trimEnd()
        val add = addition.trim()
        if (add.isEmpty()) return null
        if (cur.contains(add)) return null
        return if (cur.isEmpty()) add else cur + "\n" + add
    }

    fun execute(context: Context, arguments: String, sessionId: String): String {
        val ctx = context.applicationContext
        val args = runCatching { JSONObject(arguments) }.getOrElse {
            return "参数不是合法 JSON：${it.message}"
        }
        val addition = args.optString("addition").trim()
        val reason = args.optString("reason").trim()
        val scope = args.optString("scope").trim().lowercase().ifBlank { "session" }
        if (scope != "session" && scope != "group") return "scope 只能是 session 或 group。"
        check(addition)?.let { return "没有提交：$it" }
        if (sessionId.isBlank()) return "当前会话不可用，无法提交提示词候选。"

        val targetId = if (scope == "group") {
            com.rokidlab.phone.store.ChatStateHolder.sessionGroupId(sessionId)
        } else sessionId
        if (targetId.isBlank()) {
            return "当前会话不属于任何分组，无法写分组提示词；可改用 scope=session。"
        }
        val current = if (scope == "group") {
            com.rokidlab.phone.store.ChatStateHolder.groupPrompt(targetId)
        } else {
            com.rokidlab.phone.store.ChatStateHolder.sessionPrompt(sessionId)
        }
        val next = merged(current, addition)
            ?: return "这条偏好已经在当前附加提示里了，无需重复添加。"

        // 用户确认（人工门控替代自动评估器）：拉不起界面/超时都按"不采纳"处理，绝不静默写入
        val note = runCatching {
            AskUserChannel.askParsed(ctx, buildQuestionArguments(addition, reason))
        }.getOrElse { e ->
            Log.w(TAG, "ask failed: ${e.message}")
            return "确认界面没能弹出，本次没有修改。"
        }
        if (!isApproved(note)) {
            recordHistory(ctx, scope, targetId, addition, reason, "rejected")
            return "用户没有采纳这条提示词建议，未做任何修改。"
        }

        // 改前留快照（可回退）——不碰 SKILL.md/工具库等其它资产格式
        val key = "prompt:$scope:$targetId"
        runCatching {
            val chain = AssetVersionStore.chain(ctx, key)
            if (chain == null || chain.currentContent != current) {
                AssetVersionStore.commit(ctx, key, current, "baseline before prompt patch")
            }
        }
        // ChatStateHolder 是 UI 状态（SnapshotStateList），写入必须回主线程
        val apply = Runnable {
            runCatching {
                if (scope == "group") {
                    com.rokidlab.phone.store.ChatStateHolder.appendGroupPrompt(targetId, addition)
                } else {
                    com.rokidlab.phone.store.ChatStateHolder.setSessionPrompt(sessionId, next)
                }
            }.onFailure { e -> Log.w(TAG, "apply prompt patch failed: ${e.message}") }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run() else Handler(Looper.getMainLooper()).post(apply)
        // 采纳后的内容记成新版本（提交时间 = 采纳时间 ⇒ P3 复盘能把样本切到"采纳前/后"两侧对比）
        runCatching {
            AssetVersionStore.commit(ctx, key, next, "prompt patch (+${addition.take(40)})")
            trackKey(ctx, key)
        }
        recordHistory(ctx, scope, targetId, addition, reason, "applied")
        return "用户已采纳：已把「$addition」加入${if (scope == "group") "分组" else "本会话"}的附加提示，" +
            "之后的对话都会带上这条偏好。"
    }

    // ──────────────────────────────────────────────
    //  P3 闭环：被采纳过的提示词 key 名单 + 自动/手动回滚入口
    // ──────────────────────────────────────────────

    private const val KEY_TRACKED = "tracked_keys"
    private const val MAX_TRACKED = 40

    /** 一条提案历史（可观测面板展示用） */
    data class PatchEntry(
        val scope: String,
        val targetId: String,
        val addition: String,
        val reason: String,
        val status: String,
        val ts: Long,
    )

    /** 经本工具采纳过的提示词 key（`prompt:<scope>:<targetId>`）；P3 复盘按这份名单找提示词资产 */
    fun trackedKeys(context: Context): List<String> = runCatching {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray(p.getString(KEY_TRACKED, "[]"))
        (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
    }.getOrDefault(emptyList())

    private fun trackKey(ctx: Context, key: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(p.getString(KEY_TRACKED, "[]")) }.getOrDefault(JSONArray())
        val list = (0 until arr.length())
            .mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
            .filter { it != key } + key
        val out = JSONArray()
        list.takeLast(MAX_TRACKED).forEach { out.put(it) }
        p.edit().putString(KEY_TRACKED, out.toString()).apply()
    }

    /** 把某条提示词 key 从 tracked_keys 移除（面板"清空"提示词偏好时用；提案历史保留作审计） */
    fun untrackKey(context: Context, key: String) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(p.getString(KEY_TRACKED, "[]")) }.getOrDefault(JSONArray())
        val out = JSONArray()
        (0 until arr.length())
            .mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
            .filter { it != key }
            .forEach { out.put(it) }
        p.edit().putString(KEY_TRACKED, out.toString()).apply()
    }

    /**
     * 清空某会话/分组当前的附加提示词（面板"清空"用；用户显式操作，直接写空不比对旧值）。
     * ChatStateHolder 是 UI 状态 ⇒ 切主线程执行并等待结果。
     */
    fun clearLive(context: Context, scope: String, targetId: String): Boolean = onMain {
        try {
            if (scope == "group") {
                com.rokidlab.phone.store.ChatStateHolder.setGroupPrompt(targetId, "")
            } else {
                com.rokidlab.phone.store.ChatStateHolder.setSessionPrompt(targetId, "")
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "clearLive failed: ${e.message}")
            false
        }
    }

    /** 最近的提案历史（旧→新）；损坏/缺失按空列表 */
    fun history(context: Context): List<PatchEntry> = runCatching {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray(p.getString(KEY_HISTORY, "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            PatchEntry(
                scope = o.optString("scope"),
                targetId = o.optString("targetId"),
                addition = o.optString("addition"),
                reason = o.optString("reason"),
                status = o.optString("status"),
                ts = o.optLong("ts"),
            )
        }
    }.getOrDefault(emptyList())

    /**
     * P3 自动回滚 / 面板手动回滚：把一条提示词追加段恢复成 [targetContent]。
     * 只在当前实际内容仍等于 [expectedCurrent]（= 版本链最新版内容，期间没人手改过）时才写 —
     * 避免覆盖用户后来手改的偏好。ChatStateHolder 是 UI 状态 ⇒ 切主线程执行并等待结果。
     * 返回是否真的写回。
     */
    fun restore(
        context: Context,
        scope: String,
        targetId: String,
        expectedCurrent: String,
        targetContent: String,
    ): Boolean {
        val block: () -> Boolean = {
            try {
                val live = if (scope == "group") {
                    com.rokidlab.phone.store.ChatStateHolder.groupPrompt(targetId)
                } else {
                    com.rokidlab.phone.store.ChatStateHolder.sessionPrompt(targetId)
                }
                if (live.trim() != expectedCurrent.trim()) {
                    false
                } else {
                    if (scope == "group") {
                        com.rokidlab.phone.store.ChatStateHolder.setGroupPrompt(targetId, targetContent)
                    } else {
                        com.rokidlab.phone.store.ChatStateHolder.setSessionPrompt(targetId, targetContent)
                    }
                    true
                }
            } catch (e: Throwable) {
                Log.w(TAG, "restore failed: ${e.message}")
                false
            }
        }
        return onMain(block)
    }

    /** 在主线程执行并同步等待结果（已在主线程则直接执行）；超时/失败按 false 兜底 */
    private fun onMain(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val handler = Handler(Looper.getMainLooper())
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicBoolean(false)
        val posted = handler.post {
            try {
                if (block()) result.set(true)
            } catch (e: Throwable) {
                Log.w(TAG, "onMain block failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        return runCatching {
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            result.get()
        }.getOrDefault(false)
    }

    /** 留存提案历史（审计用，独立 prefs，不碰其它资产） */
    private fun recordHistory(
        ctx: Context,
        scope: String,
        targetId: String,
        addition: String,
        reason: String,
        status: String,
    ) {
        runCatching {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = runCatching { JSONArray(p.getString(KEY_HISTORY, "[]")) }.getOrDefault(JSONArray())
            arr.put(JSONObject().apply {
                put("scope", scope)
                put("targetId", targetId)
                put("addition", addition)
                put("reason", reason)
                put("status", status)
                put("ts", System.currentTimeMillis())
            })
            while (arr.length() > MAX_HISTORY) arr.remove(0)
            p.edit().putString(KEY_HISTORY, arr.toString()).apply()
        }.onFailure { Log.w(TAG, "recordHistory failed: ${it.message}") }
    }
}
