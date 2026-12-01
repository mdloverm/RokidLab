package com.rokidlab.phone.ai.ptc

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * **工具绑定桥**（阶段四 4b-2，2026-12-01）：guest 程序里的 `await tools.<名字>(args)`
 * → 既有对话工具执行通道。
 *
 * DSH 语义对齐（`core/tool-executor-ptc` 的 binding + 有序车道）：
 *  - **嵌套派发与主循环同管线**：本桥不自带任何判定逻辑，dispatch 闭包由调用方
 *    （AiConversationService）注入 [executeToolInTurn] —— 审批闸门 / 分组收窄 /
 *    伪工具分支 / 效果核验全部**同源**，程序内到达的工具调用与直调走同一份安全语义；
 *  - **绑定名 = 本轮装配集合全集**（真实工具 + 伪工具，用户拍板）——「模型在 SDK 声明段
 *    看到的」与「程序内调得动的」同源；
 *  - **单一 Mutex 有序车道**（DSH 有序驱动车道的同构简化）：两个理由——
 *    ① `ApprovalGate.authorizationSink` 是全局 set/restore（executeToolInTurn 进出口），
 *    并发派发会互相踩踏；串行化后 set/restore 严格 LIFO，嵌套语义成立；
 *    ② 4b-2 不做并发度分类（DSH parallel/exclusive 两类车道留待后续需要时再引入），
 *    程序内并行 await 也安全。
 *
 * 线程模型：quickjs-kt 的绑定协程跑在 QuickJs 实例的 `Dispatchers.Default` 上，
 * 而工具执行是阻塞 IO——派发统一 `withContext(Dispatchers.IO)`，不占死 Default 线程池
 * （guest `Promise.all` 十路工具时也不会饿死其他 JS 作业）。
 *
 * 错误契约沿用 [PtcBinding]（4b-1）：**错误不抛**，原样以文本回填给 guest——
 * 程序可检查返回文本决定继续或中止（DSH 是把工具错误抛成 ToolCallError，
 * 本实现的等义形是"错误文本当返回值"，模型在下一轮读到的是同一份信息）。
 */
class PtcToolBridge(
    /** 外层 run_code 直调的 callId——子派发 callId 由它派生（DSH `${callId}:ptc:${n}`） */
    private val outerCallId: String,

    /**
     * 嵌套派发通道（调用方注入）。入参：子 callId / 工具名 / 参数 JSON 文本（guest
     * 首参的 wire 形，见 [PtcMarshalling]）；返回工具结果文本。
     */
    private val dispatch: suspend (callId: String, name: String, argsJson: String) -> String,
) {

    /** 有序车道：同一程序的全部嵌套派发串行（见类注释 ①②） */
    private val lane = Mutex()

    /** 子派发序号：callId 生成 + 观测（`outer:ptc:1`、`outer:ptc:2`…） */
    private val seq = AtomicInteger()

    /**
     * 按工具名装配绑定表。**不在表里的名字 guest 侧是 undefined**——调用即 TypeError
     * 中止程序（与 DSH 绑定表只含已声明 schema 同口径）。
     */
    fun bindings(toolNames: Collection<String>): Map<String, PtcEngine.PtcBinding> =
        toolNames.associateWith { name ->
            PtcEngine.PtcBinding { argsJson ->
                val callId = PtcRunCode.subCallId(outerCallId, seq.incrementAndGet())
                lane.withLock {
                    withContext(Dispatchers.IO) {
                        runCatching { dispatch(callId, name, argsJson) }
                            .getOrElse { e ->
                                "工具 $name 派发异常：${e.message ?: e.javaClass.simpleName}"
                            }
                    }
                }
            }
        }
}
