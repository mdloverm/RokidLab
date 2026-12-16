package com.rokidlab.phone.glasses

/**
 * 眼镜 IMU 流的所有权仲裁器（2026-12-15，lease 改造 P1）。
 *
 * ## 为什么需要它
 *
 * 眼镜端 IMU 是**设备级单例流**，但手机端有 8 个入口各自直发 `imu_ctrl`
 * （审批/选择题/头动查询/头动订阅/常驻开关/probe re-arm+stop）。彼此不知道对方存在，
 * 只能靠「数据新鲜度」当所有权代理指标 —— 结果交互手势本身产生的新鲜数据被
 * probe 误判成「流活着但没人要」而发 stop，掐断正在等待的确认手势。
 *
 * `screenOffKeepAlive` 布尔标志是同一问题的另一症状：它假设「常驻消费者 = 保活」，
 * 但共享流无法表达「多个 owner 中任意一个要保活」，各入口各自算快照必然漂移。
 *
 * ## 本类做什么
 *
 * 把「谁在用流」从**隐式推测**变成**显式租约**：owner 用稳定 id 登记
 * [acquire] / 归还 [release]；[reconcile] 是**唯一**发 `imu_ctrl` 的决策点，
 * 且只在「期望态相对上次成功下发态发生变化」时才发帧 —— 重复 acquire 被吸收，
 * 并发切换开关不会漂移，帧量骤降。
 *
 * - `wantRun  = 有任意未过期租约`
 * - `wantKeep = 有任意 RESIDENT 租约`（只有 wantRun 时才有意义）
 *
 * ## 关键语义
 *
 * - **正常归还秒停**：release 立刻 reconcile； TTL 只是「代码崩了忘还」的保险丝，
 *   不参与正常交互时长控制。
 * - **失败不记账**：sender 返回非 0 时不更新 lastSent*，下次 reconcile 自动重试（自愈）。
 * - **force 只续命不杀流**：probe re-arm 用 [reconcile] 的 force=true 在「有租约但流断了」
 *   时补发 start；force 在 wantRun=false 时不发 stop，停流权只在 release/TTL 手里。
 *
 * ## 为什么持锁做发送
 *
 * acquire/release 来自不同线程（工具执行 / CXR 回调 / probe IO），
 * reconcile 整段（含 sender 调用）在 [lock] 内串行化：
 * ① 避免两个线程同时判定「需要发」造成双发；② 保证 lastSent* 与实际发送顺序严格一致。
 * `sendImuControl` 是轻量本地信令（不阻塞等 IO），持锁成本可接受。
 *
 * 纯 JVM 无 Android 依赖（时钟与发送器通过构造注入），便于单测。
 */
internal class ImuStreamLease(
    private val sender: (start: Boolean, screenOffKeepAlive: Boolean) -> Int,
    private val clock: () -> Long,
) {
    enum class Kind { RESIDENT, INTERACTION }

    data class Lease(
        val owner: String,
        val kind: Kind,
        val deadline: Long,
    )

    /** 一次决策的结果，供调用方记日志 / 单测断言。 */
    data class Decision(
        val reason: Reason,
        val sent: Boolean = false,
        val start: Boolean = false,
        val keepAlive: Boolean = false,
        val senderCode: Int = 0,
    ) {
        enum class Reason {
            NO_CHANGE,   // 期望态没变（幂等吸收）
            STATE_CHANGED, // 期望态变了，已发
            FORCED,      // probe 强制补发 start
            SEND_FAILED, // 发送失败，lastSent* 未更新，下次会重试
        }
    }

    companion object {
        /** INTERACTION 分级 TTL（2026-12-15 产品事实修订，详见方案文档分级表） */
        const val TTL_CONFIRM_MS = 40_000L
        const val TTL_CHOICE_MS = 125_000L
        const val TTL_QUERY_MS = 10_000L
        const val TTL_HEAD_MOTION_MS = 60_000L

        /** 常驻租约 owner id（方案文档 3.2，集中定义避免调用方散落字面量漂移） */
        const val RESIDENT_RULES = "resident:rules"
        const val RESIDENT_SHAKE = "resident:shake"
        const val RESIDENT_HEADUP = "resident:headup"

        /**
         * 交互租约 owner 前缀（方案文档 3.2）。confirm/choice 带**每次请求的唯一 id**：
         * 主循环两级泳道会并发弹两个确认，若共用单一 owner，先结束的那个 release 会误停
         * 另一个还在等待手势的流（H1 同类 bug）。带 id 后靠多 owner 计数天然隔离。
         */
        const val OWNER_CONFIRM = "interaction:confirm:"
        const val OWNER_CHOICE = "interaction:choice:"
        const val OWNER_QUERY = "interaction:query"
        const val OWNER_HEAD_MOTION = "interaction:headmotion:"

        fun confirmOwner(id: String) = OWNER_CONFIRM + id
        fun choiceOwner(id: String) = OWNER_CHOICE + id
        fun headMotionOwner(owner: String) = OWNER_HEAD_MOTION + owner
    }

    // ── 交互租约语义 API（P3）：owner 命名 + 分级 TTL 集中在此，调用方不散落字面量 ──

    fun acquireConfirm(id: String) = acquire(confirmOwner(id), Kind.INTERACTION, TTL_CONFIRM_MS)
    fun releaseConfirm(id: String) = release(confirmOwner(id))
    fun acquireChoice(id: String) = acquire(choiceOwner(id), Kind.INTERACTION, TTL_CHOICE_MS)
    fun releaseChoice(id: String) = release(choiceOwner(id))
    fun acquireQuery() = acquire(OWNER_QUERY, Kind.INTERACTION, TTL_QUERY_MS)
    fun releaseQuery() = release(OWNER_QUERY)
    fun acquireHeadMotion(owner: String) = acquire(headMotionOwner(owner), Kind.INTERACTION, TTL_HEAD_MOTION_MS)
    fun releaseHeadMotion(owner: String) = release(headMotionOwner(owner))

    /**
     * 对齐三个常驻消费者开关（P2 主入口）：每个判据独立 acquire/release 一个 RESIDENT 租约。
     * 由 reconcile 自动决策 —— 重复同步幂等、keepAlive 取「任意常驻在租」。
     * @return 本次同步是否触发了下发（供日志/对账；false = 期望态未变，零发送）
     */
    fun syncResident(rulesArmed: Boolean, shakeArmed: Boolean, headUpArmed: Boolean): Boolean {
        var sent = false
        listOf(
            RESIDENT_RULES to rulesArmed,
            RESIDENT_SHAKE to shakeArmed,
            RESIDENT_HEADUP to headUpArmed,
        ).forEach { (owner, armed) ->
            val d = if (armed) acquire(owner, Kind.RESIDENT, 0) else release(owner)
            sent = sent || d.sent
        }
        return sent
    }

    private val lock = Any()
    private val leases = LinkedHashMap<String, Lease>()

    /** 上次**成功下发**的期望态；null = 从未发过。失败不更新 → 下次 reconcile 重试。 */
    private var lastSentRun: Boolean? = null
    private var lastSentKeep: Boolean = false

    /**
     * 登记/续租一个 owner。RESIDENT 无期限；INTERACTION 以 clock()+ttlMs 为界。
     * 同一 owner 重复 acquire = 续租（刷新 deadline，不改 kind）。
     */
    fun acquire(owner: String, kind: Kind, ttlMs: Long): Decision = synchronized(lock) {
        val deadline = if (kind == Kind.RESIDENT) Long.MAX_VALUE else clock() + ttlMs
        leases[owner] = Lease(owner, kind, deadline)
        reconcileLocked(force = false)
    }

    /** 显式归还。最后一次归还时 reconcile 会发 stop。 */
    fun release(owner: String): Decision = synchronized(lock) {
        if (leases.remove(owner) == null) {
            Decision(Decision.Reason.NO_CHANGE) // 未知 owner：幂等，不触发任何发送
        } else {
            reconcileLocked(force = false)
        }
    }

    /**
     * 重算期望态并按需下发。供三类调用：owner 变更（内部自动调）、
     * probe re-arm（force=true，流断了补发 start）、周期 ticker（清理过期租约）。
     *
     * @param force true = 即使期望态没变也补发一次 start（仅 wantRun=true 时有效）；
     *   wantRun=false 时忽略 force，不发 stop —— 停流权只在 release/TTL。
     */
    fun reconcile(force: Boolean = false): Decision = synchronized(lock) {
        reconcileLocked(force)
    }

    /** 是否有任意未过期租约（probe 判断是否值得 re-arm 用；只读，不清理）。 */
    fun hasActive(): Boolean = synchronized(lock) { leases.values.any { it.deadline > clock() } }

    /** 未过期租约数（日志/状态对账用）。 */
    fun activeCount(): Int = synchronized(lock) { leases.values.count { it.deadline > clock() } }

    /** 当前租约快照（日志用，按 owner 排序保证稳定输出）。 */
    fun snapshot(): String = synchronized(lock) {
        val now = clock()
        leases.entries
            .filter { it.value.deadline > now }
            .sortedBy { it.key }
            .joinToString(",") { (owner, lease) -> "$owner:${describeRemaining(lease, now)}" }
            .ifEmpty { "none" }
    }

    /** 测试/接线重置：清空全部租约与下发态（不自动发帧）。 */
    internal fun reset() = synchronized(lock) {
        leases.clear()
        lastSentRun = null
        lastSentKeep = false
    }

    // ── 内部实现（调用方必须持 [lock]） ──

    private fun reconcileLocked(force: Boolean): Decision {
        val now = clock()
        // 过期租约清理（RESIDENT deadline=MAX 永不过期）
        val it = leases.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.deadline <= now) it.remove()
        }

        val active = leases.values
        val wantRun = active.isNotEmpty()
        val wantKeep = wantRun && active.any { it.kind == Kind.RESIDENT }
        val valKeep = if (wantRun) wantKeep else false

        val changed = lastSentRun != wantRun || (wantRun && lastSentKeep != valKeep)
        if (!changed && !(force && wantRun)) {
            return Decision(Decision.Reason.NO_CHANGE)
        }

        // 发送失败不记账：保留 lastSent*，下次 reconcile 会重试
        val code = try {
            sender(wantRun, valKeep)
        } catch (e: Exception) {
            -3 // 与 DeviceControlService.sendImuControl 的异常返回码一致
        }
        if (code == 0) {
            lastSentRun = wantRun
            lastSentKeep = valKeep
            return Decision(
                if (force && !changed) Decision.Reason.FORCED else Decision.Reason.STATE_CHANGED,
                sent = true, start = wantRun, keepAlive = valKeep, senderCode = code,
            )
        }
        return Decision(
            Decision.Reason.SEND_FAILED, sent = false, start = wantRun,
            keepAlive = valKeep, senderCode = code,
        )
    }

    private fun describeRemaining(lease: Lease, now: Long): String =
        if (lease.deadline == Long.MAX_VALUE) "${lease.kind.name[0]}∞"
        else "${lease.kind.name[0]}${(lease.deadline - now).coerceAtLeast(0L)}ms"
}
