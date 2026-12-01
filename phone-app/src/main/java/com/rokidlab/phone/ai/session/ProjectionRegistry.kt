package com.rokidlab.phone.ai.session

/**
 * 会话投影**机制引擎** —— 阶段 C「补机制」第一批（2026-11-24）。
 *
 * ## 权威依据（官方源码逐条对齐，非反推）
 * `packages/session/session-projection/src/index.ts`（官方 HEAD `4b399c39`）。
 * practices.md:26-27 的机制要求在此落地：
 * - **纯同步折叠**：[Definition.apply] 收到不关心的事件必须返回**同一状态引用**——
 *   `Object.is` 相等即零下游成本（不重算 view、不发通知）；
 * - **发布抑制**：[Definition.view] 同值必须返回同引用，引擎用双槽缓冲按引用比较，
 *   引用没变就不进变更流；
 * - **stateVersion checkpoint**：状态字段或折叠语义变化时 bump [Definition.stateVersion]；
 *   checkpoint 行 `(ver, seq, val)` 只是折叠捷径——restore 时版本不符即丢弃整行重折；
 * - **一位下锚**（[restoreFloor]）：尾部读从「最低可用水位 -1」开始，使 restore 能识别
 *   日志被截短（崩溃修复）而不是把陈旧行当现值；
 * - **引用计数共享**：同 key 同 stateVersion 的多次注册共享一个单元（官方动机：
 *   一个 preset 的 N 个 session 注册同一 key N 次，不能让第一个注销者拆掉大家的投影）；
 *   最后一次注销后单元变成 released predecessor——不再被 drive，但 checkpoint 仍读它。
 *
 * ## 与官方的差异（如实声明，不伪装）
 * - 官方 state 用 Zod schema 校验；Lab 用 [Definition.parseState] 钩子（null=不校验，
 *   非 null 且返回 null=行无效被丢弃/restore 抛错）。
 * - 官方 checkpoint 的 `val` 是 structuredClone 的**脱离拷贝**；Lab 状态约定是不可变
 *   数据类，引用共享即总拷贝——提供 [Definition.cloneState] 钩子供可变状态定义者。
 * - 官方注册表订阅 `session/event` 并对老会话惰性全折；Lab 引擎是**被驱动**的：
 *   调用方（持有日志的 AgentSessionManager）逐事件 [drive]，冷读走 [restore]。
 *   官方 `hydrate`（预装精确切面）未实现——Lab 没有对应 prepared-session 概念，不产假接口。
 * - 官方 stateOf(session,key) 已废弃（读走注册句柄）；Lab 只有句柄读。
 *
 * 纯 JVM、零 Android 依赖，可单测。
 */
internal class ProjectionRegistry<E : Any>(private val seqOf: (E) -> Long) {

    /** checkpoint 行：官方 `ProjectionCheckpointRow`（val 字段因 Kotlin 关键字改名 value）。 */
    class CheckpointRow(val ver: Int, val seq: Long, val value: Any?)

    /** 一致读切面：官方 `ProjectionSnapshot`。 */
    class Snapshot(val asOfSeq: Long, val values: Map<String, Any?>)

    /** 事件级变更流的一条变更。 */
    class Change(val key: String, val value: Any?)

    /** [restore] 的返回：切面快照 + 该切面刷新后的 checkpoint 行（可直接写回缓存）。 */
    class RestoreResult(val snapshot: Snapshot, val checkpoint: Map<String, CheckpointRow>)

    /**
     * 一个域的状态驱动计算单元（官方 `ProjectionDefinition` 的 Lab 版）。
     * 全部函数必须纯同步；状态必须 plain JSON 可序列化（checkpoint 前提）。
     * 泛型 E 自带（嵌套类拿不到外层类参数），注册时由 [register] 强制与注册表一致。
     */
    class Definition<S : Any, E>(
        val key: String,
        val stateVersion: Int,
        /** 空日志的初始态；header 是会话不可变元数据（Lab 可传 null）。 */
        val init: (header: Any?, inheritedEventCount: Long) -> S,
        /** 纯迁移：不关心的事件返回同一状态引用。 */
        val apply: (state: S, event: E) -> S,
        /** Client view（wire.view）；null = host-only。同值必须返回同引用。 */
        val view: ((S) -> Any?)? = null,
        /** Session 摘要是否携带本单元（默认 true）。 */
        val summary: Boolean = true,
        /** 持久化状态校验（官方 stateSchema 的 Lab 版）；null=不校验，返回 null=无效。 */
        val parseState: ((Any?) -> S?)? = null,
        /** checkpoint 脱离拷贝；null=共享引用（前提：状态不可变）。 */
        val cloneState: ((S) -> S)? = null,
    )

    /** 注册句柄：读走句柄（官方 stateOf(session,key) 已废弃的教训）。 */
    inner class Handle<S : Any> internal constructor(private val reg: Registration<E>) {
        /** 官方 effect disposer 语义：二次 dispose 是 no-op，refs 不会减成负数。 */
        private var disposed = false

        fun stateOf(sessionId: String): S {
            @Suppress("UNCHECKED_CAST")
            return cellFor(reg, sessionId).state as S
        }

        /** 注销一个引用；最后一次注销后单元退出 drive/snapshot，cell 保留供 checkpoint。 */
        fun dispose() {
            if (disposed) return
            disposed = true
            reg.refs -= 1
            if (reg.refs == 0) summaryKeySet = null
        }
    }

    /** One session's per-unit cell (the Lab version of the official UnitCell). */
    internal class Cell(
        @JvmField var state: Any?,
        @JvmField var observedSeq: Long,
        /** view double-slot buffer `[prev, cur]` (official UnitCell.views). */
        @JvmField var prevView: Any?,
        @JvmField var curView: Any?,
    )

    /** 类型擦除后的单元视图（官方 ErasedDefinition）；internal 因为 Handle 构造签名要引用它。 */
    internal class Registration<E>(
        @JvmField val key: String,
        @JvmField val stateVersion: Int,
        @JvmField val summary: Boolean,
        @JvmField val initFn: (Any?, Long) -> Any?,
        @JvmField val applyFn: (Any?, E) -> Any?,
        @JvmField val viewFn: ((Any?) -> Any?)?,
        @JvmField val parseFn: ((Any?) -> Any?)?,
        @JvmField val cloneFn: ((Any?) -> Any?)?,
        @JvmField val cells: MutableMap<String, Cell> = HashMap(),
        @JvmField var refs: Int = 1,
    )

    private val registrations = LinkedHashMap<String, Registration<E>>()
    private var summaryKeySet: Set<String>? = null
    private val listeners = ArrayList<(String, String, Any?, Long) -> Unit>()
    private val eventListeners = ArrayList<(String, List<Change>, Long) -> Unit>()
    /** 每 session 已驱到的最后事件 seq（官方从 session.seq 读；Lab 引擎自己记账）。 */
    private val sessionSeqs = HashMap<String, Long>()

    // ── 注册 ─────────────────────────────────────────────────

    /**
     * 注册一个单元。同 key 同 stateVersion 共享（refs+1）；不同 stateVersion 拒绝
     * （官方原文语义：共享意味着同一条折叠语义，版本不同就不是同一个投影）。
     * released predecessor（refs==0）再注册时整单元替换（cell 不继承——新语义重折）。
     */
    fun <S : Any> register(def: Definition<S, E>): Handle<S> {
        if (def.stateVersion < 0) {
            throw IllegalArgumentException(
                "session projection \"${def.key}\" stateVersion must be a non-negative integer, got ${def.stateVersion}",
            )
        }
        val erased = Registration<E>(
            key = def.key,
            stateVersion = def.stateVersion,
            summary = def.summary,
            initFn = def.init,
            applyFn = { state, event -> def.apply(@Suppress("UNCHECKED_CAST") (state as S), event) },
            viewFn = def.view?.let { v -> { state: Any? -> v(@Suppress("UNCHECKED_CAST") (state as S)) } },
            parseFn = def.parseState?.let { p -> { raw: Any? -> p(raw) } },
            cloneFn = def.cloneState?.let { c -> { state: Any? -> c(@Suppress("UNCHECKED_CAST") (state as S)) } },
        )
        val existing = registrations[def.key]
        if (existing == null || existing.refs == 0) {
            registrations[def.key] = erased
        } else {
            if (existing.stateVersion != erased.stateVersion) {
                throw IllegalArgumentException(
                    "session projection key \"${def.key}\" is already registered at stateVersion " +
                        "${existing.stateVersion}; refusing to share it with stateVersion ${erased.stateVersion}",
                )
            }
            if (existing.summary != erased.summary) {
                throw IllegalArgumentException(
                    "session projection key \"${def.key}\" is already registered with " +
                        "summary=${existing.summary}; refusing to share it with summary=${erased.summary}",
                )
            }
            existing.refs += 1
            return Handle(existing)
        }
        summaryKeySet = null
        return Handle(erased)
    }

    // ── 变更流 ───────────────────────────────────────────────

    /** 订阅单元级变更（view 按引用变化才发）；返回退订函数。 */
    fun onChanged(listener: (sessionId: String, key: String, value: Any?, seq: Long) -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    /** 订阅事件级变更（一个事件改动≥1个可见单元才发，按注册序聚合）；返回退订函数。 */
    fun onEventChanged(listener: (sessionId: String, changes: List<Change>, seq: Long) -> Unit): () -> Unit {
        eventListeners += listener
        return { eventListeners.remove(listener) }
    }

    // ── 驱动 ─────────────────────────────────────────────────

    /**
     * 逐事件 eager 驱动（官方 `session/event` 订阅的手动版）：每个**存活**单元过一遍
     * apply。忽略事件=同引用=零下游；状态引用变了才重算 view、按引用比较后才发通知。
     * 单元抛错：停止本事件后续单元，但**已发生的变更仍到达事件级监听器**（官方语义），
     * 然后原样上抛。
     */
    fun drive(sessionId: String, event: E) {
        val seq = seqOf(event)
        sessionSeqs[sessionId] = seq
        val changes = ArrayList<Change>()
        var driveError: Throwable? = null
        for (reg in registrations.values) {
            if (reg.refs == 0 || driveError != null) break
            val cell = cellFor(reg, sessionId)
            val newState = try {
                reg.applyFn(cell.state, event)
            } catch (t: Throwable) {
                driveError = t
                break
            }
            // 水位前进不看变化（官方 UnitCell.observedSeq 语义）
            cell.observedSeq = seq
            if (newState !== cell.state) {
                cell.state = newState
                val viewFn = reg.viewFn ?: continue
                val newView = viewFn(newState)
                if (newView !== cell.curView) {
                    cell.prevView = cell.curView
                    cell.curView = newView
                    changes.add(Change(reg.key, newView))
                    for (l in listeners.toList()) runCatching { l(sessionId, reg.key, newView, seq) }
                }
            }
        }
        if (changes.isNotEmpty()) {
            for (l in eventListeners.toList()) runCatching { l(sessionId, changes, seq) }
        }
        driveError?.let { throw it }
    }

    // ── 读面 ─────────────────────────────────────────────────

    /** 每 session 已驱到的最后事件 seq；没驱动过 = -1（官方空日志切面）。 */
    fun lastSeq(sessionId: String): Long = sessionSeqs[sessionId] ?: -1L

    /**
     * 一致读切面：只算**存活的 wire 单元**（host-only 与 released 单元既不折也不进值）；
     * 其余单元互不推进。同步——所有值与 asOfSeq 反映同一日志位置。
     */
    fun snapshot(sessionId: String, keys: Set<String>? = null): Snapshot {
        val values = LinkedHashMap<String, Any?>()
        for (reg in registrations.values) {
            if (reg.refs == 0) continue
            val viewFn = reg.viewFn ?: continue
            if (keys != null && reg.key !in keys) continue
            values[reg.key] = viewFn(cellFor(reg, sessionId).state)
        }
        return Snapshot(lastSeq(sessionId), values)
    }

    /** 摘要键集：存活的、有 wire 且未声明 summary=false 的 key；注册面变化前引用稳定。 */
    fun summaryKeys(): Set<String> {
        summaryKeySet?.let { return it }
        val keys = LinkedHashSet<String>()
        for (reg in registrations.values) {
            if (reg.refs == 0) continue
            if (reg.viewFn == null || !reg.summary) continue
            keys.add(reg.key)
        }
        summaryKeySet = keys
        return keys
    }

    // ── checkpoint（持久化缓存写读两侧）──────────────────────

    /**
     * 每 session 全部单元的状态级 checkpoint（官方 `checkpoint`）：
     * released 单元贡献该 session 的**最后 cell**（注销后写回仍带上它的最新态）。
     * value 是脱离拷贝（cloneState 钩子；不可变状态直接共享引用）。
     */
    fun checkpoint(sessionId: String): Map<String, CheckpointRow> {
        val rows = LinkedHashMap<String, CheckpointRow>()
        for (reg in registrations.values) {
            val cell = if (reg.refs == 0) reg.cells[sessionId] ?: continue else cellFor(reg, sessionId)
            val detached = reg.cloneFn?.invoke(cell.state) ?: cell.state
            rows[reg.key] = CheckpointRow(reg.stateVersion, cell.observedSeq, detached)
        }
        return rows
    }

    /**
     * restore 的尾部读起点（官方 `restoreFloor` 的**一位下锚**）：一行可用当且仅当
     * ver 与存活单元一致；缺失/版本不符的行把地板拉到 0（该 key 必须全折）。
     * 返回 = min(need) - 1，锚在最低可用水位**之下一位**——尾部由此能证明日志还
     * 伸到哪里，日志被截短时 restore 才能拒绝服务陈旧行。
     * 无存活单元返回 null（无需读日志）。
     */
    fun restoreFloor(checkpoint: Map<String, CheckpointRow>): Long? {
        var floor: Long? = null
        for (reg in registrations.values) {
            if (reg.refs == 0) continue
            val row = checkpoint[reg.key]
            val need = if (row != null && row.ver == reg.stateVersion) maxOf(row.seq + 1, 0L) else 0L
            floor = floor?.let { minOf(it, need) } ?: need
        }
        return floor?.let { maxOf(it - 1, 0L) }
    }

    /**
     * 零 I/O 读台阶（官方 `viewCheckpoint`）：ver 匹配且状态校验通过的行才出值；
     * 陈旧值只作为提示，永远不错。parseState 返回 null 的行整行丢弃。
     */
    fun viewCheckpoint(checkpoint: Map<String, CheckpointRow>, keys: Set<String>? = null): Map<String, Any?> {
        val values = LinkedHashMap<String, Any?>()
        for (reg in registrations.values) {
            if (reg.refs == 0) continue
            val viewFn = reg.viewFn ?: continue
            if (keys != null && reg.key !in keys) continue
            val row = checkpoint[reg.key] ?: continue
            if (row.ver != reg.stateVersion) continue
            val state = if (reg.parseFn != null) reg.parseFn(row.value) ?: continue else row.value
            values[reg.key] = viewFn(state)
        }
        return values
    }

    /**
     * 冷读（官方 `restore`）：每个存活单元从可用行播种、只重放尾部；
     * 行不可用且 baseSeq>0 时抛错（调用方应从 seq 0 重读——丢弃行后从中间起折不健全）；
     * 事件 seq 不连续同样抛错。返回切面快照 + 刷新后的行（只含存活单元）。
     */
    fun restore(
        checkpoint: Map<String, CheckpointRow>,
        events: List<E>,
        baseSeq: Long,
        header: Any? = null,
        inheritedEventCount: Long = 0,
    ): RestoreResult {
        val endSeq = events.lastOrNull()?.let(seqOf) ?: cursorBefore(baseSeq)
        val beforeBase = cursorBefore(baseSeq)
        val values = LinkedHashMap<String, Any?>()
        val refreshed = LinkedHashMap<String, CheckpointRow>()
        for (reg in registrations.values) {
            if (reg.refs == 0) continue
            val row = checkpoint[reg.key]
            val usable = row != null && row.ver == reg.stateVersion && row.seq >= beforeBase && row.seq <= endSeq
            if (!usable && baseSeq > 0) {
                throw IllegalStateException(
                    "session projection \"${reg.key}\" cannot restore from seq $baseSeq: " +
                        "its checkpoint row is missing, version-mismatched, or beyond the supplied log end; " +
                        "re-read from seq 0",
                )
            }
            var state = if (usable) {
                val parsed = if (reg.parseFn != null) {
                    reg.parseFn(row!!.value) ?: throw IllegalStateException(
                        "session projection \"${reg.key}\" checkpoint row failed state validation",
                    )
                } else {
                    row!!.value
                }
                parsed
            } else {
                reg.initFn(header, inheritedEventCount)
            }
            val from = if (usable) row!!.seq else beforeBase
            val startIndex = (from - baseSeq + 1).toInt()
            for (index in startIndex until events.size) {
                val event = events[index]
                val expectedSeq = baseSeq + index
                if (seqOf(event) != expectedSeq) {
                    throw IllegalStateException(
                        "session projection \"${reg.key}\" cannot restore across missing seq $expectedSeq",
                    )
                }
                state = reg.applyFn(state, event)
            }
            reg.viewFn?.let { values[reg.key] = it(state) }
            refreshed[reg.key] = CheckpointRow(reg.stateVersion, endSeq, state)
        }
        return RestoreResult(Snapshot(endSeq, values), refreshed)
    }

    // ── 内部 ─────────────────────────────────────────────────

    /** 惰性建 cell（官方语义：注册晚于事件流/会话早于注册表时首触即建）。 */
    private fun cellFor(reg: Registration<E>, sessionId: String): Cell =
        reg.cells.getOrPut(sessionId) { Cell(reg.initFn(null, 0), -1L, null, null) }

    private fun cursorBefore(seq: Long): Long = if (seq == 0L) -1L else seq - 1
}
