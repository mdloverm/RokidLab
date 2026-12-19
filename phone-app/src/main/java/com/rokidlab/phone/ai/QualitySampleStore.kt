package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 能力进化·质量样本库（度量底座的另一半，2026-12-18）。
 *
 * ## 它存什么
 * [CapabilityEvaluator] 把每一轮的结果算成一个质量分（0..100）。本库按**做法签名**
 * （工具序列，和 [CapabilityAutoTrigger.signatureOf] 同款口径）把分数滚动存起来：
 * "用这类做法的 N 次，分数分别是多少"。这就是 [CapabilityEvaluator.promotionVerdict]
 * 说的"同一批样本"——候选做法和基线做法各有一条样本曲线，对照才成立。
 *
 * ## 为什么按签名而不是按资产 id
 * 一/二期产物（技能/自动工具）本身还没有稳定的"哪个资产导致了这一轮"的归因链。
 * 做法签名是**现成且客观**的聚合键（做了同一类事 ⇒ 同一签名），先按它把度量跑起来，
 * 比等归因链完美再动手务实。将来 P4 能力图谱有了归因，换键即可，评估器与门禁零改动。
 *
 * ## 用户纠正负反馈
 * 重生成/编辑重发（dropLastTurn）时，把最近一次样本重新计为低分（[markLastRegenerated]），
 * 而不是新增一条——因为那是"同一轮被否了"，不是"又做了一轮"。这样负反馈不会稀释样本量。
 *
 * ## 纪律
 * - 独立 prefs `quality_samples`，不碰任何现有资产格式。
 * - 每个签名最多 [MAX_SAMPLES] 条，超出丢最旧（滚动窗口，防无限增长）。
 * - 全局最多 [MAX_SIGNATURES] 个签名，超出淘汰最旧更新的那个（资源有界）。
 * - 所有写入 runCatching 包裹：度量失败**绝不能拖垮主对话**（和进化二期同款"静默失败"契约）。
 */
internal object QualitySampleStore {
    private const val TAG = "QualitySampleStore"
    private const val PREFS = "quality_samples"
    private const val KEY_LAST_SIG = "last_sig"
    private const val KEY_DATA = "data"
    /** 每个做法签名的滚动样本上限 */
    const val MAX_SAMPLES = 20
    /** 最多跟踪多少个做法签名 */
    const val MAX_SIGNATURES = 40

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 存一条质量样本；返回是否成功 */
    fun record(ctx: Context, signature: String, score: Int): Boolean = runCatching {
        if (signature.isBlank()) return false
        val p = prefs(ctx)
        val data = loadData(p.getString(KEY_DATA, null))
        val key = CapabilityEvaluator.sanitizeSig(signature)
        val arr = data.optJSONArray(key) ?: JSONArray()
        // 同分不重复堆（减少噪声），但允许分数变化（进步/退步都要能看出来）
        if (arr.length() == 0 || arr.optInt(arr.length() - 1) != score) arr.put(score)
        while (arr.length() > MAX_SAMPLES) arr.remove(0)
        data.put(key, arr)
        // 签名数超上限：淘汰键名里时间戳最早的那个（签名本身带序，简单用插入顺序数组兜底）
        while (data.length() > MAX_SIGNATURES) {
            data.remove(data.keys().next())
        }
        p.edit().putString(KEY_DATA, data.toString()).putString(KEY_LAST_SIG, key).apply()
        true
    }.getOrElse { Log.w(TAG, "record failed: ${it.message}"); false }

    /** 读某签名的滚动样本（旧→新） */
    fun samples(ctx: Context, signature: String): List<Int> = runCatching {
        val data = loadData(prefs(ctx).getString(KEY_DATA, null))
        val arr = data.optJSONArray(CapabilityEvaluator.sanitizeSig(signature)) ?: return emptyList()
        (0 until arr.length()).map { arr.optInt(it) }
    }.getOrDefault(emptyList())

    /**
     * 用户对本轮回复点了重生成/编辑重发：把最近一次样本改写为低分。
     * 用 `userRegenerated` 口径重算——直接压到 0（用户明确否定了这次结果）。
     * 不新增样本 ⇒ 样本量与对照有效性不受影响。
     */
    fun markLastRegenerated(ctx: Context): Boolean = runCatching {
        val p = prefs(ctx)
        val last = p.getString(KEY_LAST_SIG, null) ?: return false
        val data = loadData(p.getString(KEY_DATA, null))
        val arr = data.optJSONArray(last) ?: return false
        if (arr.length() == 0) return false
        arr.put(arr.length() - 1, 0)
        data.put(last, arr)
        p.edit().putString(KEY_DATA, data.toString()).apply()
        true
    }.getOrElse { Log.w(TAG, "markLastRegenerated failed: ${it.message}"); false }

    // ──────────────────────────────────────────────
    //  P3：按**能力**归因的样本（带时间戳，供 [CapabilityExperiment] 对比版本前后质量）
    // ──────────────────────────────────────────────

    private const val KEY_CAP = "capdata"
    /** 每个能力最多留多少条（滚动窗口） */
    const val MAX_CAP_SAMPLES = 30

    /**
     * 记一条"本轮用过某能力"的质量样本。key 形如 `skill:<名>` / `tool:<wireName>`，
     * 由 [com.rokidlab.phone.ai.session.AgentTurn] 在工具调用时归因。
     * 时间戳用于把样本切到"某版本提交之前/之后"两侧对比。
     */
    fun recordCapability(
        context: Context,
        capKey: String,
        score: Int,
        ts: Long = System.currentTimeMillis(),
    ): Boolean = runCatching {
        if (capKey.isBlank()) return false
        val p = prefs(context)
        val data = loadData(p.getString(KEY_CAP, null))
        val key = CapabilityEvaluator.sanitizeSig(capKey)
        val arr = data.optJSONArray(key) ?: JSONArray()
        arr.put("$score:$ts")
        while (arr.length() > MAX_CAP_SAMPLES) arr.remove(0)
        data.put(key, arr)
        // 能力数有界：复用签名上限的保守值
        while (data.length() > MAX_SIGNATURES) data.remove(data.keys().next())
        p.edit().putString(KEY_CAP, data.toString()).apply()
        true
    }.getOrElse { Log.w(TAG, "recordCapability failed: ${it.message}"); false }

    /** 读某能力的样本（旧→新）：(score, ts) 列表 */
    fun capabilitySamples(context: Context, capKey: String): List<Pair<Int, Long>> = runCatching {
        val data = loadData(prefs(context).getString(KEY_CAP, null))
        val arr = data.optJSONArray(CapabilityEvaluator.sanitizeSig(capKey)) ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val s = arr.optString(i)
            val parts = s.split(":")
            if (parts.size != 2) return@mapNotNull null
            val sc = parts[0].toIntOrNull() ?: return@mapNotNull null
            val ts = parts[1].toLongOrNull() ?: return@mapNotNull null
            sc to ts
        }
    }.getOrDefault(emptyList())

    /**
     * 全部做法签名的样本（供可观测面板显示"哪类做法质量高/低"）。
     * 按样本数降序（样本多的更可信）；损坏条目跳过。永不抛异常。
     */
    fun signatureStats(context: Context): List<Pair<String, List<Int>>> = runCatching {
        val data = loadData(prefs(context).getString(KEY_DATA, null))
        data.keys().asSequence().mapNotNull { k ->
            val arr = data.optJSONArray(k) ?: return@mapNotNull null
            val xs = (0 until arr.length()).map { arr.optInt(it) }
            if (xs.isEmpty()) null else k to xs
        }.sortedByDescending { it.second.size }.toList()
    }.getOrDefault(emptyList())

    /** 解析 json，损坏按空对象（容错纪律） */
    private fun loadData(raw: String?): JSONObject {
        if (raw.isNullOrBlank()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }
}
