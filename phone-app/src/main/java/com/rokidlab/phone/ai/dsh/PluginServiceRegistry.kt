package com.rokidlab.phone.ai.dsh

import java.util.concurrent.ConcurrentHashMap

/**
 * 轻量服务接缝（对齐 dsh "无特权内核"的 provide/inject/dispose 心智，但不引 Cordis）。
 *
 * ## 为什么是"按能力分级"而不是"万物可覆盖"
 * dsh 的内核里连 agent loop、guard 都可替换——那是因为 Cordis 的 effect/inject 有完整生命周期。
 * Lab 这边有些服务是**安全不变量的载体**（ApprovalGate 的 10 guard 全序被 I3b 逐字锁定，
 * 工具风险档被 E1 精确锁定），允许插件替换等于给第三方代码一把绕过审批的钥匙。
 * 所以本注册表把能力分成三级：
 *
 * - [Capability.SAFE_OVERRIDE]：纯计算/工厂类，插件实现产出值后先过 key.sanitize 钳制，
 *   失败/抛异常一律回落内置默认（当前：CompactionPolicy 策略、LlmRegistry 工厂）。
 * - [Capability.READ_ONLY]：插件只能登记元信息供 UI 展示，**不参与运行时判定**
 *   （当前：guard 元信息——真实求值链仍是 ToolGuards.default() 的 10 个，插件动不了）。
 * - [Capability.LOCKED]（默认）：不可替换，[provide] 直接拒绝并记原因。
 *
 * ## 为什么 key 带 Context 泛型 `<C, T>`
 * 服务不是无参单例：压缩策略要吃 contextWindow，模型工厂要吃 cfg/profile/options。
 * 把 C 编进 key，让 [inject] 统一成 `inject(key, context, builtIn)`——**插件函数的调用发生在
 * registry 内部**，于是异常边界也在这里：插件抛异常 / 返回 null / 产出值没过钳制，
 * 一律静默回落 builtIn。这是"插件坏了≠App 坏了"的真正落点（不能指望每个调用点各自 try-catch）。
 *
 * ## 生命周期
 * - [provide]：按 ownerPluginId 注册一个 provider；同 owner 同 key 重复注册以后者为准。
 * - [inject]：取当前实现；无合法覆盖用 [builtIn]。读取路径**零异常泄漏**。
 * - [dispose]：回收某插件挂载的**全部**覆盖，立刻回落内置；幂等。
 *
 * ## 并发
 * 覆盖表用 [ConcurrentHashMap]，读多写少；owner→keys 索引随 provide/dispose 维护，
 * 不持有跨调用可变状态（审计判据 §7）。
 */
internal object PluginServiceRegistry {

    enum class Capability {
        /** 纯计算/工厂，可覆盖，产出值经 sanitize 钳制 + 失败回落内置。 */
        SAFE_OVERRIDE,
        /** 只读元信息：可登记、可展示，但运行时判定不读它。 */
        READ_ONLY,
        /** 安全敏感：不可覆盖，provide 一律拒绝。 */
        LOCKED,
    }

    /** 注册结果。拒绝带原因，供 UI 展示"为什么这个能力插件改不了"。 */
    sealed interface Result {
        data object Ok : Result
        data class Rejected(val reason: String) : Result
    }

    /**
     * 服务键。 [C] = 调用上下文类型，[T] = 产出值类型。
     * 每 key 钉死 [capability] 与 [sanitize]——**钳制规则跟着 key 走，不跟着调用点走**，
     * 任何插件、任何页面拿到同一个 key 都受同一套护栏约束。
     */
    class ServiceKey<C, T : Any>(
        val id: String,
        val capability: Capability = Capability.LOCKED,
        val sanitize: (T) -> T? = { it },
    )

    /**
     * 一次绑定。 [provider] 为 null 表示 READ_ONLY（登记的是 [meta]，不产出运行时值）。
     * 用 `Any?` 存储 + 类型擦除，类型安全由 [ServiceKey] 的 C/T 在 inject 处还原。
     */
    private data class Binding(
        val capability: Capability,
        val ownerPluginId: String,
        val provider: ((Any?) -> Any?)?,
        val meta: Any? = null,
    )

    /** key.id → 当前覆盖（最多一个：后注册者胜出，dispose 后回落内置）。 */
    private val bindings = ConcurrentHashMap<String, Binding>()
    /** ownerPluginId → 它挂载的 key.id 集合，供 [dispose] 精确回收，不误伤别的插件。 */
    private val ownedKeys = ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * 注册一个可覆盖实现。
     * [provider] 接收 [C] 上下文、产出 [T] 值；null impl 只用于 [Capability.READ_ONLY]。
     *
     * 拒绝条件：key 是 [Capability.LOCKED]；SAFE_OVERRIDE 但 provider 为 null。
     * ⚠️ 钳制**不在注册时做**——那时还没有 C 上下文，产出值也还没生成；
     * 钳制在 [inject] 产出值后立刻做（见下方）。
     */
    fun <C, T : Any> provide(
        key: ServiceKey<C, T>,
        ownerPluginId: String,
        provider: ((C) -> T)?,
    ): Result {
        if (key.capability == Capability.LOCKED) {
            return Result.Rejected("能力 ${key.id} 是安全敏感服务，禁止插件覆盖")
        }
        if (key.capability == Capability.SAFE_OVERRIDE && provider == null) {
            return Result.Rejected("能力 ${key.id} 要求非空实现")
        }
        @Suppress("UNCHECKED_CAST")
        val erased = provider as? ((Any?) -> Any?)
        bindings[key.id] = Binding(key.capability, ownerPluginId, erased)
        ownedKeys.computeIfAbsent(ownerPluginId) { ConcurrentHashMap.newKeySet() }.add(key.id)
        return Result.Ok
    }

    /** 只读登记：供 UI 展示插件声明了什么（如 guard 元信息），运行时判定不读它。 */
    fun <C, T : Any> registerReadOnly(
        key: ServiceKey<C, T>,
        ownerPluginId: String,
        meta: T,
    ): Result {
        if (key.capability != Capability.READ_ONLY) {
            return Result.Rejected("能力 ${key.id} 不是只读元信息键")
        }
        bindings[key.id] = Binding(Capability.READ_ONLY, ownerPluginId, null, meta)
        ownedKeys.computeIfAbsent(ownerPluginId) { ConcurrentHashMap.newKeySet() }.add(key.id)
        return Result.Ok
    }

    /**
     * 解析当前有效值。**热路径零异常泄漏**：
     * 无覆盖 / 只读键 / 插件函数抛异常 / 返回 null / 产出值没过 [ServiceKey.sanitize] → [builtIn]。
     *
     * 注意 [builtIn] 是**调用方的内置函数**且按 C 上下文求值——它本身是实验室代码，不做 runCatching
     * （内置逻辑出错应该照常暴露，不能被插件的兜底机制掩盖）。只有插件路径包在 try 里。
     */
    @Suppress("UNCHECKED_CAST")
    fun <C, T : Any> inject(key: ServiceKey<C, T>, context: C, builtIn: (C) -> T): T {
        val b = bindings[key.id] ?: return builtIn(context)
        if (b.capability == Capability.READ_ONLY) return builtIn(context)
        val provider = b.provider ?: return builtIn(context)
        val produced = try {
            provider(context)
        } catch (t: Throwable) {
            return builtIn(context)
        }
        val typed = produced as? T ?: return builtIn(context)
        val clean = try {
            key.sanitize(typed)
        } catch (t: Throwable) {
            null
        } ?: return builtIn(context)
        return clean
    }

    /** 读取只读登记元信息（UI 展示用）；无登记或键类型不符返回 null。 */
    @Suppress("UNCHECKED_CAST")
    fun <C, T : Any> readOnlyMeta(key: ServiceKey<C, T>): T? {
        val b = bindings[key.id]?.takeIf { it.capability == Capability.READ_ONLY } ?: return null
        return b.meta as? T
    }

    /** 回收某插件的全部覆盖。幂等：owner 不存在也返回 0。 */
    fun dispose(ownerPluginId: String): Int {
        val keys = ownedKeys.remove(ownerPluginId) ?: return 0
        var removed = 0
        keys.forEach { id ->
            // 只移除仍属于该 owner 的绑定：防止 A 注册后 B 又覆盖、dispose(A) 误删 B 的实现。
            if (bindings[id]?.ownerPluginId == ownerPluginId) {
                bindings.remove(id)
                removed++
            }
        }
        return removed
    }

    /** 当前登记的 Owner 快照（只读，供诊断 UI）；返回新 map，调用方改动不影响内部状态。 */
    fun ownerSnapshot(): Map<String, String> =
        bindings.mapValues { it.value.ownerPluginId }.toMap()

    /** 仅供测试复位。生产代码禁止调用——那会把用户启用的插件覆盖悄悄清掉。 */
    internal fun clearAllForTest() {
        bindings.clear()
        ownedKeys.clear()
    }
}
