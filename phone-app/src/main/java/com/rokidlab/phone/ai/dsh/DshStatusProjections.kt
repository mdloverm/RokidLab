package com.rokidlab.phone.ai.dsh

import com.rokidlab.phone.ai.session.ProjectionRegistry
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.TurnEnd

/**
 * native status adapter（阶段 B 第一批，2026-11-24）——官方 token-meter 投影的 Lab 折叠。
 *
 * ## 权威依据（官方源码逐条对齐，非反推）
 * `packages/llm/token-meter/src/{projection,usage-projection}.ts`（官方 HEAD `4b399c39`）：
 * - `tokenUsage` view = 4 个不相交桶 `{uncachedInputTokens, outputTokens, cacheReadTokens,
 *   cacheWriteTokens}`；同 (turn,step) 的重复采样按 `addReplacing` **替换**不叠加。
 * - `contextPressure` view = `{pressureTokens?, projectedTokens?, contextWindow?}`，全部可选、
 *   `summary: false`；官方口径 pressureTokens = **最近一次请求**的 prompt 侧用量
 *   （input + cacheRead + cacheWrite，不含输出）。
 *
 * ## 与官方的差异（如实声明，不伪装）
 * 1. **事件源粒度**：官方从 `assistant/message` 的 per-request usage 折；Lab 事件流只有
 *    [TurnEnd] 的**轮级合计**（本轮所有模型调用的 sum）。因此：
 *    - `tokenUsage` totals = 各轮合计再求和，语义与官方一致 ✅；
 *    - `pressureTokens` 官方口径拿不到——Lab 用 `promptTokens / modelCalls` 摊平出
 *      轮内均值当"最近一次请求"的参考值：单请求轮精确，多请求轮**偏小**（轮内请求
 *      prompt 单调递增，均值 < 最后一次）。刻意选"绝不虚大"的方向：压力表虚报比低估
 *      更伤信任。真正的修法 = 事件流加 per-request usage 事件（改事件流要同步 5 处，
 *      属投影迁移立项），届时删掉这个启发式。
 * 2. **projectedTokens / contextWindow 不产**：官方 projectedTokens 依赖 surface 逐事件
 *    重定价（foldSurfaceProjection），contextWindow 来自官方 `request/context` 事件——
 *    Lab 都没有对应事件源。contextWindow 走 Lab 命名空间键 `lab/contextWindow` 显式广告
 *    （见 [DshStatusDriver.advertiseContextWindow]），不冒充官方键。
 * 3. **cacheWriteTokens 恒 0**：DeepSeek 自动缓存没有 cache-write 概念，0 是真值不是填充。
 * 4. **采样完整性**：官方一条 usage 记录四桶齐发；Lab 的 promptTokens/completionTokens
 *    可独立缺席（服务端没返回）。两者**都非空**才算一次完整采样，缺任一整轮不计——
 *    与 SessionEvent.kt "缺字段=不知道，绝不兜 0" 的既有约定同口径。
 * 5. stateVersion 从 1 起算：这是 **Lab 状态形状**的版本谱系，不是官方 schema 的版本号
 *    （官方 tokenUsage=2/contextPressure=6 是他们自己的状态演进史）。
 *
 * 纯 JVM、零 Android 依赖，可单测。
 */
internal object DshStatusProjections {

    // ===== 官方投影键（SessionProjectionMap 的键名照抄） =====

    const val KEY_TOKEN_USAGE = "tokenUsage"
    const val KEY_CONTEXT_PRESSURE = "contextPressure"

    /**
     * Lab 命名空间的上下文窗口广告键（**非官方键**，前缀 `lab/` 与 lab/agentState 同规）。
     * 官方 contextWindow 来自 `request/context` 事件，Lab 没有；模型能力表在发轮时刻
     * 广告一次，插件读 `ctx.projection.get("lab/contextWindow")`。
     */
    const val KEY_LAB_CONTEXT_WINDOW = "lab/contextWindow"

    // ===== tokenUsage =====

    /**
     * 官方 `tokenUsageProjectionDefinition` 的 Lab 版。
     *
     * 状态：`{totals: 4桶, last: {turn, buckets}?}`——last 是"最近一轮的采样"，同轮
     * 重复 [TurnEnd]（中断补记等路径）按官方 addReplacing 替换不叠加。
     * view = totals（状态子对象，引用稳定：状态不变则 view 同引用）。
     */
    fun tokenUsage(): ProjectionRegistry.Definition<Map<String, Any?>, SessionRecord> =
        ProjectionRegistry.Definition(
            key = KEY_TOKEN_USAGE,
            stateVersion = 1,
            init = { _, _ -> mapOf("totals" to zeroBuckets(), "last" to null) },
            apply = { state, record -> foldTokenUsage(state, record.event as? TurnEnd) },
            view = { state -> state["totals"] },
            summary = true,
            parseState = { raw -> parseTokenUsageState(raw) },
        )

    private fun zeroBuckets(): Map<String, Int> = mapOf(
        "uncachedInputTokens" to 0,
        "outputTokens" to 0,
        "cacheReadTokens" to 0,
        "cacheWriteTokens" to 0,
    )

    private fun bucketsOf(end: TurnEnd): Map<String, Int>? {
        // 两个用量字段都非空才算完整采样；缺任一 = 服务端没给全 = 这轮不计（不兜 0）
        val prompt = end.promptTokens ?: return null
        val completion = end.completionTokens ?: return null
        val cacheHit = end.promptCacheHitTokens ?: 0
        return mapOf(
            // Lab promptTokens 是含缓存命中部分的输入侧合计 → 未命中部分 = 合计 - 命中
            "uncachedInputTokens" to maxOf(0, prompt - cacheHit),
            "outputTokens" to completion,
            "cacheReadTokens" to cacheHit,
            // DeepSeek 无 cache-write 概念：恒 0 是真值（见文件头差异声明 3）
            "cacheWriteTokens" to 0,
        )
    }

    private fun addBuckets(left: Map<String, Int>, right: Map<String, Int>, sign: Int): Map<String, Int> =
        mapOf(
            "uncachedInputTokens" to left["uncachedInputTokens"]!! + sign * right["uncachedInputTokens"]!!,
            "outputTokens" to left["outputTokens"]!! + sign * right["outputTokens"]!!,
            "cacheReadTokens" to left["cacheReadTokens"]!! + sign * right["cacheReadTokens"]!!,
            "cacheWriteTokens" to left["cacheWriteTokens"]!! + sign * right["cacheWriteTokens"]!!,
        )

    private fun foldTokenUsage(state: Map<String, Any?>, end: TurnEnd?): Map<String, Any?> {
        if (end == null) return state
        val buckets = bucketsOf(end) ?: return state
        @Suppress("UNCHECKED_CAST")
        val totals = state["totals"] as Map<String, Int>
        val last = state["last"] as? Map<*, *>
        val lastTurn = (last?.get("turn") as? Number)?.toInt()
        return if (lastTurn != null && lastTurn == end.turn) {
            // 同轮重复 TurnEnd：官方 addReplacing——先减旧采样再加新采样
            @Suppress("UNCHECKED_CAST")
            val lastBuckets = last!!["buckets"] as Map<String, Int>
            mapOf(
                "totals" to addBuckets(addBuckets(totals, lastBuckets, -1), buckets, 1),
                "last" to mapOf("turn" to end.turn, "buckets" to buckets),
            )
        } else {
            mapOf(
                "totals" to addBuckets(totals, buckets, 1),
                "last" to mapOf("turn" to end.turn, "buckets" to buckets),
            )
        }
    }

    /** checkpoint 读回的校验（官方 stateSchema 的 Lab 角色）；看不懂的行返回 null。 */
    private fun parseTokenUsageState(raw: Any?): Map<String, Any?>? {
        val state = raw as? Map<String, Any?> ?: return null
        val totals = state["totals"] as? Map<*, *> ?: return null
        for (k in zeroBuckets().keys) {
            val v = totals[k] as? Number ?: return null
            if (v.toInt() < 0) return null
        }
        val last = state["last"]
        if (last != null) {
            val m = last as? Map<*, *> ?: return null
            if (m["turn"] !is Number) return null
            if (m["buckets"] !is Map<*, *>) return null
        }
        return state
    }

    // ===== contextPressure =====

    /**
     * 官方 `contextPressureProjectionDefinition` 的 Lab 版（Lab 子集）。
     *
     * 状态/view：`{pressureTokens: N}`——独立 last-wins 槽位（官方同款：最新采样盖旧的）。
     * contextWindow/projectedTokens 不产（见文件头差异声明 2）；pressureTokens 按
     * 轮内均值摊平（差异声明 1）。
     */
    fun contextPressure(): ProjectionRegistry.Definition<Map<String, Any?>, SessionRecord> =
        ProjectionRegistry.Definition(
            key = KEY_CONTEXT_PRESSURE,
            stateVersion = 1,
            init = { _, _ -> emptyMap<String, Any?>() },
            apply = { state, record -> foldContextPressure(state, record.event as? TurnEnd) },
            view = { state -> state },
            summary = false,
            parseState = { raw -> parseContextPressureState(raw) },
        )

    private fun foldContextPressure(state: Map<String, Any?>, end: TurnEnd?): Map<String, Any?> {
        if (end == null) return state
        val prompt = end.promptTokens ?: return state
        val calls = end.modelCalls ?: 1
        // 摊平启发式（差异声明 1）：官方口径是"最近一次请求的 prompt 侧用量"，
        // Lab 只有轮级合计；单请求轮 calls<=1 时合计就是那一次请求的值，精确。
        val perCall = if (calls > 1) Math.round(prompt.toDouble() / calls).toInt() else prompt
        if (perCall < 0) return state
        val current = state["pressureTokens"] as? Number
        if (current != null && current.toInt() == perCall) return state
        return mapOf("pressureTokens" to perCall)
    }

    private fun parseContextPressureState(raw: Any?): Map<String, Any?>? {
        val state = raw as? Map<String, Any?> ?: return null
        val pressure = state["pressureTokens"] ?: return state
        return if (pressure is Number && pressure.toInt() >= 0) state else null
    }

    // ===== view → wire JSON =====

    /**
     * 投影 view（Map）转推送 JSON。刻意**手拼**而非 `JSONObject(Map)`：该构造器在
     * Android 与 JVM 测试用的 org.json 实现里可用性/版本行为不一（ProjectionValueStore
     * 教训：两套 org.json 行为有差异）。本文件 view 只含数字/null 字符串键，转义面极小。
     */
    fun viewJson(view: Any?): String {
        // P1-6：展示层**永不抛**（DSH presenters display-only 纪律）。旧数据/自定义 Map
        // 的 toString() 抛错时降级成空对象，不让它中断整条历史重放。
        return try {
            val map = view as? Map<*, *> ?: return "{}"
            val sb = StringBuilder("{")
            var first = true
            for ((k, v) in map) {
                if (!first) sb.append(',')
                first = false
                sb.append('"').append(k.toString()).append("\":")
                when (v) {
                    null -> sb.append("null")
                    is Number, is Boolean -> sb.append(v.toString())
                    else -> sb.append('"')
                        .append(v.toString().replace("\\", "\\\\").replace("\"", "\\\""))
                        .append('"')
                }
            }
            sb.append('}').toString()
        } catch (_: Exception) {
            "{}"
        }
    }
}

/**
 * 状态适配**纯驱动**（机制与 Android 壳分离，JVM 可单测）。
 *
 * 职责：把 [SessionRecord] 流喂进 [ProjectionRegistry]（tokenUsage + contextPressure 两个
 * 官方键），把 view 变更按官方 wire.view 形状推给回调方；冷启动（进程首次见到某会话）
 * 从 `loadHistory` 全量重放——重放期间**静默**（不推中间值），重放完一次性推终值切面。
 *
 * ## 与官方的差异（如实声明）
 * - 官方 restore 支持「checkpoint 播种 + 只重放尾部」；Lab [ProjectionRegistry.restore]
 *   是**纯冷读不写回 cells**（无状态回填 API），驱动方无法从 checkpoint 续折——所以
 *   本驱动一律全量重折，checkpoint 只**写**不读（省的是未来迁移项目的折叠成本，
 *   对本驱动自身没有收益）。等 ProjectionRegistry 提供状态回填 API 后改为 restore 路径。
 * - 会话切换以"下一条 record 属于哪个会话"为准（观察者侧无会话切换通知）；重放由
 *   `loadHistory` 提供者返回该会话全部事件（含已落盘的本条）。
 */
internal class DshStatusDriver(
    /** 投影值出口（key, valueJson, seq）；seq 由驱动按 key 单调保证（官方高 seq 胜出前提）。 */
    private val push: (key: String, valueJson: String, seq: Long) -> Unit,
    /** checkpoint 写回（每次真实变更后调；实现方决定落盘策略）。 */
    private val saveCheckpoint: (sessionId: String, rows: Map<String, ProjectionRegistry.CheckpointRow>) -> Unit,
    /** 某会话的全部历史事件（含触发本次调用的这条）；冷重放数据源。 */
    private val loadHistory: (sessionId: String) -> List<SessionRecord>,
    /**
     * 投影单元折叠失败的出口（2026-12-12）。默认 no-op 保持既有单测与调用方不变；
     * 生产装配应接入日志面板——单个投影 key 失败必须可见，但不能拖垮其它 key。
     */
    private val onFailure: (sessionId: String, failures: List<ProjectionRegistry.Failure>) -> Unit = { _, _ -> },
) {

    private val registry = ProjectionRegistry<SessionRecord> { it.seq }
    private var replaying = false
    private var currentSessionId: String? = null
    private var lastDrivenSeq = 0L
    private val viewSeqs = HashMap<String, Long>()
    private var advertisedWindow: Int? = null
    private var advertisedOnce = false

    init {
        registry.register(DshStatusProjections.tokenUsage())
        registry.register(DshStatusProjections.contextPressure())
        // 事件级变更流：只推真正变化的键；每次变更后写 checkpoint（write-behind，
        // 变更频率 = 每轮一次 TurnEnd，量级毫不足虑）。
        registry.onEventChanged { sessionId, changes, _ ->
            if (replaying) return@onEventChanged
            for (change in changes) pushView(change.key, change.value)
            runCatching { saveCheckpoint(sessionId, registry.checkpoint(sessionId)) }
        }
    }

    /**
     * record 进来。会话切换（含首次）→ 该会话全量重放；同会话 → 增量驱动。
     *
     * ⚠️ 去重判据 = seq：观察者入队与执行器消费之间可能有新事件追加，而冷重放的
     * `loadHistory` 读的是**当时的文件**——重放可能已覆盖本条（seq ≤ 已驱水位），
     * 此时再增量折一遍就是**双计**（token 用量翻倍的静默错误）。所以同会话增量路径
     * 先查水位，重放已覆盖的直接丢弃。
     */
    fun onRecord(sessionId: String, record: SessionRecord) {
        if (sessionId != currentSessionId) {
            currentSessionId = sessionId
            coldReplay(sessionId, record)
            return
        }
        if (record.seq <= lastDrivenSeq) return
        val failures = registry.drive(sessionId, record)
        if (failures.isNotEmpty()) onFailure(sessionId, failures)
        lastDrivenSeq = record.seq
    }

    /**
     * 上下文窗口广告（Lab 命名空间键 [DshStatusProjections.KEY_LAB_CONTEXT_WINDOW]）。
     * 值没变不推；null / 非正数（窗口未知）同样作为一次有效值 `{}` 推送——把"曾经
     * 有过、现在未知"表达出去，而不是静默保留旧值。
     */
    fun advertiseContextWindow(window: Int?) {
        val effective = window?.takeIf { it > 0 }
        if (advertisedOnce && advertisedWindow == effective) return
        advertisedWindow = effective
        advertisedOnce = true
        val json = if (effective != null) "{\"contextWindow\":$effective}" else "{}"
        push(DshStatusProjections.KEY_LAB_CONTEXT_WINDOW, json, nextSeq(DshStatusProjections.KEY_LAB_CONTEXT_WINDOW))
    }

    /**
     * 会话切换后的全量重放：静默驱动 → 推终值切面 → 写 checkpoint。
     *
     * 触发本条 record 的去重：历史里已含它（正常情形，append 先落盘后派发）就不重折；
     * 历史读失败/为空/没覆盖它（竞态兜底）→ 单独折它，**绝不丢采样**。
     */
    private fun coldReplay(sessionId: String, trigger: SessionRecord) {
        val events = runCatching { loadHistory(sessionId) }.getOrElse { emptyList() }
        val covered = events.any { it.seq == trigger.seq }
        replaying = true
        try {
            // 逐 key 隔离失败（2026-12-12）：drive 不再抛错、也不中断后续事件，
            // 失败以清单返回，统一在末尾报出——一个投影 key 的 bug 不拖垮整个会话。
            val failures = ArrayList<ProjectionRegistry.Failure>()
            for (event in events) failures += registry.drive(sessionId, event)
            if (!covered) failures += registry.drive(sessionId, trigger)
            if (failures.isNotEmpty()) onFailure(sessionId, failures)
        } finally {
            replaying = false
        }
        lastDrivenSeq = maxOf(events.lastOrNull()?.seq ?: 0L, if (covered) 0L else trigger.seq)
        // 终值切面一次性补推（官方 hydrate 的动机：切面直接可用，不逐事件播报）
        val snapshot = registry.snapshot(sessionId)
        for ((key, value) in snapshot.values) pushView(key, value)
        runCatching { saveCheckpoint(sessionId, registry.checkpoint(sessionId)) }
    }

    /**
     * 展示推送：P1-6 显式化"presenter 重放软失败分离"。
     *
     * 展示序列化（[DshStatusProjections.viewJson]）与推送回调都属于 **display-only** 路径：
     * 历史重放时可能在旧 schema 的 map 上执行，任何失败都只能跳过这一键，
     * 绝不中断 coldReplay 的终值切面循环或 onEventChanged 的其余键。
     * 执行路径（registry.drive）仍旧硬失败并由外层 runCatching 单独兜住，两者分离。
     */
    private fun pushView(key: String, value: Any?) {
        runCatching {
            val json = DshStatusProjections.viewJson(value)
            push(key, json, nextSeq(key))
        }
    }

    private fun nextSeq(key: String): Long {
        val seq = (viewSeqs[key] ?: 0L) + 1L
        viewSeqs[key] = seq
        return seq
    }
}
