package com.rokidlab.phone.ai.dsh

import org.json.JSONObject

/**
 * 插件服务台账（2026-11-24，阶段 C：把两套服务面收敛成同一真相源）。
 *
 * ## 现状问题（C1 要解决的）
 * 改造前存在**两套互不知情**的服务面：
 * - Kotlin 侧 [PluginServiceRegistry]：三级能力（SAFE_OVERRIDE / READ_ONLY / LOCKED）+ 覆盖表；
 * - WebView 侧 `host.js` 的 `providedServices`：插件 A 发布、插件 B 取用 + 未知服务 stub 降级。
 * 两者各记一套账，诊断口只能看到半边——"这个服务到底是谁提供的、是真实现还是 stub"
 * 没有单一答案。
 *
 * ## 本台账的做法
 * 不合并**存储**（两侧生命周期与作用域本质不同：Kotlin 是进程级覆盖，JS 是单 WebView 内的
 * 插件间共享），而是合并**视图**：JS 侧 report-all 上报它的服务声明，本台账与
 * [PluginServiceRegistry.ownerSnapshot] 的 Kotlin 覆盖合并成一张表，诊断/插件中心读这一张。
 *
 * 判据：服务名在两边的**语义级别必须可见**（`hosted` / `provided` / `consumed` / `stub`），
 * 不允许出现"有个服务"却说不清它是真实现还是防崩垫片的情况（A0 证据纪律的延伸）。
 *
 * ## 线程
 * 桥回调在 JavaBridge 线程、Kotlin 覆盖在任意线程读；[applyReport] 同步替换单面报告，
 * [unifiedSnapshot] 读时合并（不做缓存 = 没有缓存失效问题，调用频率是诊断级）。
 */
internal object DshServiceBus {

    /** 服务声明的一个来源条目。 */
    data class Declaration(
        /** 表面（panel / overlay / seat:<槽名>） */
        val surface: String,
        val pluginId: String,
        /** 服务名（官方命名空间形态：`dsh-client-*` / `remote.settings` / 插件自名） */
        val name: String,
        /** provided（本插件发布）/ consumed（本插件取用）/ stub（防崩垫片）/ unsupported（Lab 明确拒绝） */
        val kind: Kind,
    ) {
        enum class Kind { PROVIDED, CONSUMED, STUB, UNSUPPORTED }
    }

    /** 统一视图一行：同名服务可能同时来自 JS 与 Kotlin。 */
    data class UnifiedRow(
        val name: String,
        /** Kotlin 侧覆盖它的 owner（null = 无 Kotlin 覆盖） */
        val kotlinOwner: String?,
        /** JS 侧提供它的插件（null = 无 JS 提供者） */
        val jsProviders: List<String>,
        /** JS 侧消费它的插件 */
        val jsConsumers: List<String>,
        /** JS 侧只是 stub 的消费者（证据级别 UNVERIFIED） */
        val stubConsumers: List<String>,
        /**
         * JS 侧**明确拒绝**它的消费者（P1，2026-12-16）：Lab 知道这个服务、但体系里
         * 没有承载物（`uiWorkspace` / `workspaces`），成员调用会 reject 而不是假装成功。
         * 与 [stubConsumers] 的区别：stub 是「不知道、先兜住」，这里是「知道且明确不给」。
         */
        val unsupportedConsumers: List<String> = emptyList(),
    ) {
        /** 该服务在 Lab 里的真实状态：hosted = Kotlin 原生服务（有实现或可覆盖）。 */
        val hosted: Boolean get() = kotlinOwner != null
    }

    // surface → (pluginId → declarations)。同一表面重报整面替换（report-all）。
    private val surfaces = LinkedHashMap<String, Pair<String, List<Declaration>>>()

    /**
     * 解析 JS 上报：`{"pluginId":"eva","provided":["theme"],"consumed":["sessions"],
     * "stubs":["module:x"],"unsupported":["uiWorkspace"]}`。坏 JSON / 缺 pluginId → null（整条拒绝）。
     * `unsupported` 缺省（旧版 host.js 不发）时按空处理，不报错。
     */
    fun parseReport(json: String): Pair<String, List<Declaration>>? {
        val o = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return null
        }
        val pluginId = o.optString("pluginId")
        if (pluginId.isEmpty()) return null
        val out = ArrayList<Declaration>()
        fun collect(key: String, kind: Declaration.Kind) {
            val arr = o.optJSONArray(key) ?: return
            for (i in 0 until arr.length()) {
                val name = arr.optString(i)
                if (name.isNotEmpty()) out += Declaration("", pluginId, name, kind)
            }
        }
        collect("provided", Declaration.Kind.PROVIDED)
        collect("consumed", Declaration.Kind.CONSUMED)
        collect("stubs", Declaration.Kind.STUB)
        collect("unsupported", Declaration.Kind.UNSUPPORTED)
        return pluginId to out
    }

    /** 写面：surface 整面替换 + 把表面名补进每条声明。 */
    @Synchronized
    fun applyReport(surface: String, parsed: Pair<String, List<Declaration>>) {
        val (pluginId, decls) = parsed
        surfaces[surface] = pluginId to decls.map { it.copy(surface = surface) }
    }

    @Synchronized
    fun clearSurface(surface: String) {
        surfaces.remove(surface)
    }

    /**
     * 统一视图：JS 声明 ∪ Kotlin 覆盖，按服务名聚合。
     * Kotlin 侧用 [PluginServiceRegistry.ownerSnapshot]（key.id → owner）作为"宿主原生服务"面。
     */
    fun unifiedSnapshot(kotlin: Map<String, String> = PluginServiceRegistry.ownerSnapshot()): List<UnifiedRow> {
        val byName = LinkedHashMap<String, MutableRow>()
        fun row(name: String) = byName.getOrPut(name) { MutableRow() }
        for ((name, owner) in kotlin) {
            row(name).kotlinOwner = owner
        }
        synchronized(this) {
            for ((_, pair) in surfaces) {
                for (d in pair.second) {
                    val r = row(d.name)
                    when (d.kind) {
                        Declaration.Kind.PROVIDED -> r.providers += d.pluginId
                        Declaration.Kind.CONSUMED -> r.consumers += d.pluginId
                        Declaration.Kind.STUB -> r.stubConsumers += d.pluginId
                        Declaration.Kind.UNSUPPORTED -> r.unsupportedConsumers += d.pluginId
                    }
                }
            }
        }
        return byName.map { (name, r) ->
            UnifiedRow(
                name = name,
                kotlinOwner = r.kotlinOwner,
                jsProviders = r.providers.distinct(),
                jsConsumers = r.consumers.distinct(),
                stubConsumers = r.stubConsumers.distinct(),
                unsupportedConsumers = r.unsupportedConsumers.distinct(),
            )
        }.sortedBy { it.name }
    }

    /** 诊断 JSON（插件中心 / __dshDebug 消费）。 */
    fun diagnosticJson(): String {
        val rows = unifiedSnapshot()
        return rows.joinToString(",", "[", "]") { r ->
            buildString {
                append('{')
                append("\"name\":").append(JSONObject.quote(r.name))
                append(",\"hosted\":").append(r.hosted)
                append(",\"kotlinOwner\":").append(r.kotlinOwner?.let { JSONObject.quote(it) } ?: "null")
                append(",\"jsProviders\":[").append(r.jsProviders.joinToString(",") { JSONObject.quote(it) }).append(']')
                append(",\"jsConsumers\":[").append(r.jsConsumers.joinToString(",") { JSONObject.quote(it) }).append(']')
                append(",\"stubConsumers\":[").append(r.stubConsumers.joinToString(",") { JSONObject.quote(it) }).append(']')
                append(",\"unsupportedConsumers\":[").append(r.unsupportedConsumers.joinToString(",") { JSONObject.quote(it) }).append(']')
                append('}')
            }
        }
    }

    internal fun clearAllForTest() = surfaces.clear()

    private class MutableRow {
        var kotlinOwner: String? = null
        val providers = ArrayList<String>()
        val consumers = ArrayList<String>()
        val stubConsumers = ArrayList<String>()
        val unsupportedConsumers = ArrayList<String>()
    }
}

/**
 * surface 生命周期唯一释放钩子（2026-12-14）：插件覆盖层/面板 dispose 时三份台账必须同生同灭。
 * 此前只有 [DshSlotLedger.clearSurface] 被生产调用，命令与服务台账残留 ⇒ 卸载/换肤后
 * 陈旧命令仍进 `/` 菜单、诊断快照被污染。调用方一律用这里，不要再单点清一个台账。
 */
object DshSurfaceLifecycle {
    fun clear(surface: String) {
        DshSlotLedger.clearSurface(surface)
        DshServiceBus.clearSurface(surface)
        DshCommandLedger.clearSurface(surface)
    }
}
