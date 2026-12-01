package com.rokidlab.phone.store

import android.os.Handler
import android.os.Looper
import com.rokidlab.phone.ai.session.AssistantMessage
import com.rokidlab.phone.ai.session.SessionLog
import com.rokidlab.phone.ai.session.SessionRecord
import com.rokidlab.phone.ai.session.ToolResult
import org.json.JSONObject

/**
 * durable 事件源接线（阶段 C 第三机制，2026-11-24）。
 *
 * 官方契约（practices.md:28）：插件等 durable 事件（turn/end 等），不轮询 agent/status。
 * host.js 机制面（ctx.on + window.__dshEmitEvent）上一批已就绪；本文件把 Lab 侧的
 * 轮次状态变化映射成官方事件名与 payload 推给所有已注册 WebView。
 *
 * payload 形状照抄官方源码（deepseek-harness @4b399c39）：
 * - `turn/start` → data `{ turn: N }`（session-format-catalog/tests/catalog.spec.ts:184）
 * - `turn/end`   → data `{ turn: N, reason: { kind } }`；TurnEndReasonMap（core/session/types.ts:215）
 *   的 kind 全集 = completed/aborted/blocked/error/max-tokens/interrupted/forked，
 *   Lab 的 ok/failed 只映射 `completed` / `error`（error 按 types.ts 注释的
 *   `{ message, code }` 扁平形状，code=UNKNOWN）。
 *
 * **如实声明的边界**：
 * - 轮号是 Lab 自增序数（host 侧没有官方 turn 计数器在 PetTurnSignal 聚合点可用）；
 * - `turn/start` 只在 labBusy 上升沿发（ChatScreen.sending 唯一写入点）；眼镜语音等
 *   不经过 sending 的入口会「有 end 无 start」——mapper 把孤儿 end 自成一轮，轮号单调；
 * - waiting（AWAITING_CONFIRM）没有官方 durable 事件名，不伪造——桌宠的举手姿态
 *   继续走既有 1s 轮询快照路径（practices 只禁轮询 agent/status 问轮次完成）；
 * - `assistant/message` / `tool/result` 粒度事件需动 trace sink 细化，本批不做。
 */

/** 纯逻辑：状态边沿 → (事件名, payload JSON)。JVM 可单测，payload 手拼不依赖 org.json。 */
internal class DshTurnEventMapper {

    private var lastBusy = false
    private var turnNo = 0

    /**
     * labBusy 边沿检测：false→true 发 `turn/start`（轮号自增）；其余组合不产事件
     * （true→false 的完成信号由 [onReport] 的 turn/end 承担，payload 更准）。
     */
    fun onBusy(busy: Boolean): Pair<String, String>? {
        val rising = busy && !lastBusy
        lastBusy = busy
        if (!rising) return null
        turnNo += 1
        return TURN_START to "{\"turn\":$turnNo}"
    }

    /**
     * 一轮完成（PetTurnSignal.report，LabApplication 全局 trace sink 覆盖全部 4 条入口）。
     * 若自上次 end 后没有见过 start（眼镜语音等入口），本 end 自成一轮：轮号自增，
     * 保证 turn 序号对插件始终单调不减。
     */
    fun onReport(ok: Boolean): Pair<String, String> {
        if (!lastBusy) turnNo += 1
        lastBusy = false
        val reason = if (ok) {
            "{\"kind\":\"completed\"}"
        } else {
            "{\"kind\":\"error\",\"error\":{\"message\":\"lab turn failed\",\"code\":\"UNKNOWN\"}}"
        }
        return TURN_END to "{\"turn\":$turnNo,\"reason\":$reason}"
    }

    fun currentTurn(): Int = turnNo

    companion object {
        const val TURN_START = "turn/start"
        const val TURN_END = "turn/end"
    }
}

/**
 * Android 薄壳：广播走 [DshThemePush.pushEvent]（复用同一 WebView 注册表与主线程折转）。
 * 接线点：
 * - [setBusy] ← ChatScreen 的 `LaunchedEffect(sending)`（原直写 labBusy 改经此，上升沿产 turn/start）；
 * - [turnEnd] ← PetTurnSignal.report（trace sink 收尾，ok/failed → turn/end reason）。
 * 两者都可能从非主线程调用，push 内部折主线程。
 */
internal object DshEventPush {

    private val mapper = DshTurnEventMapper()

    init {
        // C-M5：durable 粒度事件源 —— 事件流汇聚点 SessionLog 的全局观察者（对象首次
        // 触碰即注册；首次触碰是 ChatScreen 的 setBusy，会话事件只会晚于此发生）。
        // 观察者只做映射 + 主线程折转，不阻塞写入路径（SessionLog 锁内派发契约）。
        // 2026-11-24：观察者签名带实例（会话身份供状态适配器用），粒度事件不区分会话。
        SessionLog.addAppendObserver { _, record -> onSessionRecord(record) }
    }

    /** ChatScreen sending 同步点：labBusy 直写改经此（语义不变 + 边沿产 turn/start）。 */
    fun setBusy(busy: Boolean) {
        DshPetOverlayState.labBusy = busy
        mapper.onBusy(busy)?.let { (name, payload) -> push(name, payload) }
        syncStateView()
    }

    /** PetTurnSignal.report 同步点：labOk 直写语义不变 + 一轮完成产 turn/end。 */
    fun turnEnd(ok: Boolean) {
        val (name, payload) = mapper.onReport(ok)
        push(name, payload)
        syncStateView()
    }

    /** PetTurnSignal.reportWaiting 同步点：labWaiting 直写语义不变 + 状态投影刷新。 */
    fun setWaiting(waiting: Boolean) {
        DshPetOverlayState.labWaiting = waiting
        syncStateView()
    }

    // ── C-M5：官方粒度 durable 事件（assistant/message / tool/result）────────

    private val granular = DshGranularEventMapper()

    /** SessionLog 观察者入口：官方粒度事件直接从数据面映射，不碰主循环。 */
    private fun onSessionRecord(record: SessionRecord) {
        granular.map(record)?.let { (name, payload) -> push(name, payload.toString()) }
    }

    // ── C-M6：wire.view —— Host 投影值推送（lab/agentState 为第一个键）────────

    private val viewSeqs = HashMap<String, Long>()
    private val lastViewJson = HashMap<String, String>()

    /**
     * 把 DshPetOverlayState 三旗推成 `lab/agentState` 投影键（sequenced 行，高 seq 胜出；
     * WebView 端 __dshApplyProjection 按官方 ProjectionValueStore 语义合并）。
     * JSON 没变就不推（省 seq 与广播）。
     */
    private fun syncStateView() {
        val json = "{\"running\":${DshPetOverlayState.labBusy}," +
            "\"waiting\":${DshPetOverlayState.labWaiting}," +
            "\"failed\":${!DshPetOverlayState.labOk}}"
        val key = VIEW_AGENT_STATE
        if (lastViewJson[key] == json) return
        lastViewJson[key] = json
        val seq = (viewSeqs[key] ?: 0L) + 1L
        viewSeqs[key] = seq
        DshThemePush.pushProjection(key, json, seq)
    }

    private fun push(name: String, payloadJson: String) {
        DshThemePush.pushEvent(name, payloadJson)
    }

    /** wire.view 已实现的投影键（官方 SessionProjectionMap 的 Lab 子集）。 */
    const val VIEW_AGENT_STATE = "lab/agentState"
}

/**
 * 官方粒度事件映射（C-M5）：SessionLog 数据面 → durable 事件名 + payload。
 *
 * payload 形状对齐官方（@4b399c39 core/session/types.ts）的 key 集合：
 * - `assistant/message` → `{turn, step, message:{role,text,partial}}`。
 *   官方 message 是 AssistantMessage（content blocks + stream + usage）；Lab 的
 *   事件流只有 text/partial —— 键名对齐，形状是 Lab 子集，**如实声明不伪装**。
 * - `tool/result` → `{turn, step, message:{role,callId,name,content,truncated}}`。
 *   官方 `error?` 字段需要显式 isError；Lab 的 ToolResult 没有失败标志位，
 *   不产 error 字段（缺省 = 无失败身份，语义安全侧）。
 *
 * 纯 JVM（org.json 在 JVM 测试可用，已有先例）；content 任意文本由 JSONObject 转义。
 */
internal class DshGranularEventMapper {

    fun map(record: SessionRecord): Pair<String, JSONObject>? = when (val e = record.event) {
        is AssistantMessage -> {
            val message = JSONObject()
                .put("role", "assistant")
                .put("text", e.text)
                .put("partial", e.partial)
            "assistant/message" to JSONObject()
                .put("turn", e.turn)
                .putOpt("step", e.step)
                .put("message", message)
        }
        is ToolResult -> {
            val message = JSONObject()
                .put("role", "tool")
                .put("callId", e.callId)
                .put("name", e.name)
                .put("content", e.content)
                .put("truncated", e.truncated)
            "tool/result" to JSONObject()
                .put("turn", e.turn)
                .putOpt("step", e.step)
                .put("message", message)
        }
        else -> null // 其余事件类型（tool/call、compaction…）本批不映射：官方契约只列了三例
    }
}
