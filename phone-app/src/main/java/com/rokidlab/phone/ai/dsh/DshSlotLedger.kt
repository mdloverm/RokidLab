package com.rokidlab.phone.ai.dsh

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * 槽位台账（2026-11-24，阶段 B 第二批：动态 slot 桥的数据面）。
 *
 * 职责：把各 WebView 表面（面板 / 覆盖层）上报的「本插件注册了哪些槽」收敛成
 * Compose 可观察的 seat 占位状态，供 seat 宿主（DshSeatHost）决定挂不挂 WebView。
 *
 * 协议：**report-all**——host.js 每次槽位注册表变更（register / dispose / 重载回收）
 * 后把**全量**槽名表去重上报（host.js 的 scheduleRender 是所有注册表变更的唯一汇聚点）；
 * 台账按表面整表替换。选 report-all 而非增量 add/remove 的原因：插件重载（LIFO 回收）
 * 是「一批 dispose + 一批 register」，增量协议要在 JS 与 Kotlin 各记一套账再对账，
 * 漂移面翻倍；整表替换无状态可漂，重载天然收敛。
 *
 * 线程约定：@JavascriptInterface 回调在 WebView 的 JavaBridge 线程，写 Compose 状态
 * 前由调用方（DshHostBridge / PetOverlayBridge）跳主线程；[applyReport] /
 * [clearSurface] 本身同步、可测（单测直接调，不经 Handler）。
 *
 * seat 表面的 WebView **不上报**（见 DshSeatHost）：seat 是渲染半边，占位判定只认
 * 面板/覆盖层这些「全量 client 真跑着」的表面——否则 seat 自己上报自己会自证占位，
 * 空座死循环（占位 → 挂 WebView → 上报 → 更占位）。
 */
object DshSlotLedger {

    /** 一个表面的槽位报告：插件 id + 当前活跃槽名全表 + 槽位声明元信息。 */
    data class SurfaceReport(
        val pluginId: String,
        val slots: List<String>,
        /**
         * 槽名 → 声明元信息（[DshSeatMeta]，2026-11-24 第十二批）。
         * 只有需要「带参声明」的槽才出现（目前只有 `conversation.chat.markdown.fence` 要语言）。
         */
        val meta: Map<String, DshSeatMeta> = emptyMap(),
    )

    // surface → report。LinkedHashMap 保持到达序（诊断输出稳定），读写都在调用方串行化
    // （主线程）；occupied 是 Compose 状态，seat 宿主读它触发重组。
    private val surfaces = LinkedHashMap<String, SurfaceReport>()

    /** 当前占位 seat 集（派生缓存，每次写面重算）。Compose 可观察。 */
    private var occupied by mutableStateOf(emptySet<DshSeat>())

    /** 纯解析：报告 JSON（`{"pluginId":"eva","slots":[…],"slotMeta":{"槽名":{…}}}`）。
     *  坏 JSON / pluginId 缺失 / slots 非数组 = null（不半信半疑，宁可当没上报）。
     *  `slotMeta` 可选（老 host 没有这一段，解析后是空表）。 */
    fun parseReport(json: String): SurfaceReport? {
        val o = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return null
        }
        val pluginId = o.optString("pluginId")
        if (pluginId.isEmpty()) return null
        val arr = o.optJSONArray("slots") ?: return null
        val slots = buildList {
            for (i in 0 until arr.length()) {
                val name = arr.optString(i)
                if (name.isNotEmpty()) add(name)
            }
        }
        val meta = LinkedHashMap<String, DshSeatMeta>()
        o.optJSONObject("slotMeta")?.let { m ->
            for (name in m.keys()) {
                val parsed = DshSeatMeta.parse(m.optJSONObject(name))
                // 只留真有内容的（空声明的键不占位，保持诊断口干净）
                if (parsed.languages.isNotEmpty()) meta[name] = parsed
            }
        }
        return SurfaceReport(pluginId, slots, meta)
    }

    /** 纯派生：全表面报告 → 占位 seat 集。任一表面报了 seat 的槽即占位（并集语义，
     *  对齐官方 list 型 seat 的 additive 性质）。 */
    fun deriveOccupied(all: Map<String, SurfaceReport>): Set<DshSeat> {
        val out = LinkedHashSet<DshSeat>()
        for (report in all.values) {
            for (name in report.slots) {
                val seat = DshSeat.seatOf(name) ?: continue
                out.add(seat)
            }
        }
        return out
    }

    /** 写面（同步）：report-all 整表替换 + 占位重算。 */
    @Synchronized
    fun applyReport(surface: String, report: SurfaceReport) {
        surfaces[surface] = report
        occupied = deriveOccupied(surfaces)
    }

    /** 表面消失（WebView 释放/渲染进程崩了）：整面摘除。幂等。 */
    @Synchronized
    fun clearSurface(surface: String) {
        if (surfaces.remove(surface) != null) occupied = deriveOccupied(surfaces)
    }

    /** seat 是否有活跃槽位（seat 宿主在组合里读——occupied 变更触发重组）。 */
    fun isOccupied(seat: DshSeat): Boolean = seat in occupied

    /**
     * seat 里第一个活跃槽名（表面到达序；seat 过滤 WebView 的 URL 参数）。
     * 调用方先读 [isOccupied] 触发重组，再读本方法取一致性快照。
     */
    @Synchronized
    fun firstSlotOf(seat: DshSeat): String? = surfaces.values.asSequence()
        .flatMap { it.slots.asSequence() }
        .firstOrNull { DshSeat.seatOf(it) == seat }

    /** 诊断快照（__dshDebug 同风格的只读面）。 */
    fun snapshot(): Map<String, SurfaceReport> = LinkedHashMap(surfaces)

    /**
     * 某具体官方槽名当前是否有活跃注册（不按 seat 归并）。
     * 用途：一个 seat 收多个槽名时选稳定优先级（BRAND 只要 mark，不要 hero.mark）。
     */
    @Synchronized
    fun hasSlot(slotName: String): Boolean =
        surfaces.values.any { slotName in it.slots }

    /**
     * 某表面的插件 id（最新报告的 pluginId）。
     * 用途：theme 句柄的 owner 归属——桥构造时插件尚未 load，只能运行时查。
     */
    @Synchronized
    fun pluginIdOf(surface: String): String? = surfaces[surface]?.pluginId?.takeIf { it.isNotEmpty() }

    /**
     * fence 槽声明的接管语言（跨表面并集；空 = 无人接管 / 未声明语言 ⇒ 一个代码块都不接管）。
     * 调用方须先读 [isOccupied]（它是 Compose 状态的读取点，触发重组）。
     */
    @Synchronized
    fun fenceLanguages(): Set<String> = surfaces.values
        .asSequence()
        .mapNotNull { it.meta["conversation.chat.markdown.fence"] }
        .flatMap { it.languages.asSequence() }
        .toSet()

    internal fun surfaceCount(): Int = surfaces.size
}
