package com.rokidlab.phone.store

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.rokidlab.phone.ai.dsh.DshThemeTokens

/**
 * 已打开 WebView 的主题令牌实时推送（阶段 A 第二批，2026-11-24）。
 *
 * 第一批只做到了「装载前注入」：面板/桌宠 WebView 在宿主页就绪时拿一次快照，
 * 之后注册表再变（换配色 / 未来阶段 C 插件 overrideTokens）就看不到。
 * 本文件补齐推送半边：注册表 onChange → 组装 [DshPluginHostLogic.buildThemeScript]
 * → 广播给所有存活 WebView（同一份脚本，先注 token 再派发 theme/change）。
 *
 * 纯逻辑 [DshThemeBroadcaster] 可 JVM 单测；Android 壳 [DshThemePush] 持有
 * WebView 强引用注册表——调用方必须在视图销毁/分离时 [DshThemePush.unregister]，
 * 否则泄漏（两个接入点见 DshPluginPanel/DshPetOverlay 的 onRelease/onDetachedFromWindow）。
 */
internal class DshThemeBroadcaster<T : Any>(
    /** 向单个目标投递脚本；抛错视为目标已坏，剔除且不中断其余目标。 */
    private val push: (T, String) -> Unit,
    /** 死亡判定（广播前剔除）；JVM 测试用假目标，Android 壳用 isAttachedToWindow。 */
    private val dead: (T) -> Boolean = { false },
) {
    private val lock = Any()
    private val targets = ArrayList<T>()

    /** 注册目标；重复注册（同一实例）幂等返回 false，不重复投递。 */
    fun register(target: T): Boolean = synchronized(lock) {
        if (targets.any { it === target }) return false
        targets.add(target)
        true
    }

    /** 注销目标；未注册过是 no-op。 */
    fun unregister(target: T) {
        synchronized(lock) { targets.removeAll { it === target } }
    }

    fun targetCount(): Int = synchronized(lock) { targets.size }

    /**
     * 广播脚本给所有存活目标；返回成功投递数。
     * push 抛错的目标当场剔除（下次广播不再尝试），其余目标继续收到。
     */
    fun broadcast(script: String): Int {
        var ok = 0
        synchronized(lock) {
            targets.removeAll { dead(it) }
            for (t in targets.toList()) {
                runCatching { push(t, script) }
                    .onSuccess { ok++ }
                    .onFailure { targets.remove(t) }
            }
        }
        return ok
    }
}

/**
 * WebView 域的推送单例：注册表订阅 [DshThemeTokens.Default] 一次，广播在主线程执行
 * （evaluateJavascript 的线程要求）；register/unregister 也折到主线程，避免调用方关心线程。
 */
internal object DshThemePush {

    private val main = Handler(Looper.getMainLooper())

    val broadcaster = DshThemeBroadcaster<WebView>(
        push = { wv, script -> wv.evaluateJavascript(script, null) },
        dead = { !it.isAttachedToWindow },
    )

    init {
        // object 首次触碰时订阅一次；此刻之前注册表的变更无需补推——
        // 两个接入点都在装载前注入最新快照，装载即拿到当前值。
        DshThemeTokens.Default.onChange { snap ->
            val script = DshPluginHostLogic.buildThemeScript(snap)
            main.post { broadcaster.broadcast(script) }
        }
    }

    fun register(view: WebView) {
        main.post { broadcaster.register(view) }
    }

    fun unregister(view: WebView) {
        main.post { broadcaster.unregister(view) }
    }

    /**
     * durable 事件广播（C-M4，2026-11-24）：`window.__dshEmitEvent(name, payload)` 投给
     * 所有存活 WebView（与主题推送共用注册表与主线程折转）。payload 由
     * [DshTurnEventMapper] 手拼（数字与已知字面量，无用户输入），name 是代码内常量。
     */
    fun pushEvent(name: String, payloadJson: String) {
        val script = "(function(){try{if(window.__dshEmitEvent)return window.__dshEmitEvent(\"" +
            name + "\"," + payloadJson + ");}catch(e){/*lab*/}return 0;})();"
        main.post { broadcaster.broadcast(script) }
    }

    /**
     * wire.view 投影值推送（C-M6，2026-11-24）：`window.__dshApplyProjection(key, value, seq)`
     * 投给所有存活 WebView。seq 由调用方按键单调自增（官方 sequenced 行「高 seq 胜出」
     * 的判据）；WebView 端合并语义在 host.js（ProjectionValueStore 官方契约的 Lab 版）。
     */
    fun pushProjection(key: String, valueJson: String, seq: Long) {
        val script = "(function(){try{if(window.__dshApplyProjection)return window.__dshApplyProjection(\"" +
            key + "\"," + valueJson + "," + seq + ");}catch(e){/*lab*/}return 0;})();"
        main.post { broadcaster.broadcast(script) }
    }
}
