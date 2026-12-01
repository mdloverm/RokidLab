package com.rokidlab.phone.ai.ptc

/**
 * guest 程序源码格式（对齐 DSH `PtcProgramFormat`，2026-12-01 4b-1）。
 *
 * DSH 的 ptc-runtime-node 用 `new AsyncFunction(...绑定名, body)` 跑 function-body
 * —— guest 代码是一个**异步函数体**，可顶层 `await` 直调宿主工具，返回值即程序结果。
 * 本引擎层等价包装为 async IIFE（见 [PtcGuestSource.wrapFunctionBody]）；
 * SCRIPT 则按普通脚本原样执行（无顶层 await 语义的简单场景）。
 */
enum class PtcFormat {
    /** 异步函数体：可顶层 await 工具调用（DSH 主格式，run_code 默认走这个） */
    FUNCTION_BODY,

    /** 普通脚本：原样 evaluate，返回最后一个表达式的值 */
    SCRIPT,
}

/**
 * 一段 PTC guest 程序的运行请求（引擎层入参，纯数据）。
 *
 * @param source guest JS 源码（[format] 决定包装方式）
 * @param timeoutMs 本轮执行的墙钟超时（withTimeout 取消协程 → quickjs-kt 经
 *   JS interrupt handler 中断执行）。宿主工具调用（绑定挂起）也计入 ——
 *   工具桥自身的时间上限由 4b-2/4b-3 另行守卫
 * @param memoryLimitBytes QuickJS 堆上限（防 runaway 分配拖垮进程）；null = 引擎缺省
 * @param maxStackSize JS 调用栈深度上限；null = 引擎缺省
 */
data class PtcGuest(
    val source: String,
    val format: PtcFormat = PtcFormat.FUNCTION_BODY,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val memoryLimitBytes: Long? = null,
    val maxStackSize: Long? = null,
) {
    companion object {
        /** 单次 guest 程序执行超时缺省（DSH 同量级：几秒内完成的计算密集任务） */
        const val DEFAULT_TIMEOUT_MS = 60_000L

        /** QuickJS 堆上限缺省：64MB —— 计算密集任务足够，runaway 分配被引擎拒绝而非 OOM 进程 */
        const val DEFAULT_MEMORY_LIMIT_BYTES = 64L * 1024 * 1024
    }
}

/**
 * guest 源码包装（纯 JVM，可单测）。
 *
 * DSH 语义对齐（ptc-runtime-node 的 function-body = `new AsyncFunction(...绑定名, body)`）：
 * 绑定在引擎层注册为全局函数（QuickJS 无 AsyncFunction 形参注入的必要 —— 一次性
 * 引擎实例，全局作用域即 guest 作用域），guest 体可顶层 `await`，IIFE 的返回值
 * 即程序结果（quickjs-kt 的 `evaluate` 会自动等待异步任务完成）。
 */
object PtcGuestSource {

    /**
     * 把异步函数体包装成 async IIFE 源码。
     * 逐字嵌入（不 trim、不改写）—— guest 的语法错误保持原样抛回，行号不漂移。
     */
    fun wrapFunctionBody(body: String): String =
        buildString {
            append("(async () => {\n")
            append(body)
            append("\n})()")
        }
}
