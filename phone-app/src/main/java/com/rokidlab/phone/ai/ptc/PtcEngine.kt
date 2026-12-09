package com.rokidlab.phone.ai.ptc

import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * **PTC 执行引擎**（阶段四 4b-1，2026-12-01）。
 *
 * 把 [QuickJs](quickjs-kt) 包成一轮式 guest 程序执行器，语义对齐 DSH 的
 * ptc-runtime（function-body + `await` 直调宿主绑定）：
 *
 *  - **每次运行独立引擎实例**（DSH 每程序一个 worker 进程的同构简化）——
 *    guest 之间的全局作用域/堆互不可见，跑完即 `close()`，无跨轮状态泄漏；
 *  - **绑定注册为全局函数**：guest 顶层 `await get_weather({...})` 直调宿主
 *    （DSH 的 AsyncFunction 形参注入在此等价于全局注册 —— 一次性实例，
 *    全局作用域即 guest 作用域）；
 *  - **数据面走 JSON wire**（[PtcMarshalling]），绑定执行体（[PtcBinding]）
 *    收发 JSON 文本 —— 引擎层不感知工具语义，4b-2 桥接 ToolRegistry；
 *  - **资源护栏**：`memoryLimit`（堆上限）、`maxStackSize`（栈深上限）、
 *    `withTimeout`（执行超时 —— 取消协程即中断 JS 执行，quickjs-kt 内建
 *    取消传导；⚠️ 当前用的是 alpha13 绑定，稳定版的 evaluationTimeoutMillis
 *    语义等价，升级时切换）。
 *
 * 本类依赖 JNI（.so），JVM 单测不可达 —— 可测部分全部下沉纯函数层
 * （[PtcGuestSource]/[PtcMarshalling]，见各自注释）；本体的正确性靠真机
 * 门禁（assembleDebug 装包）+ 4b-2/4b-3 的集成验证。
 */
object PtcEngine {

    private const val TAG = "PtcEngine"

    /**
     * 宿主工具绑定：guest 侧 `await <name>(args)` 的执行体。
     * 数据面 JSON wire（见 [PtcMarshalling]）—— 引擎层不感知工具语义。
     */
    fun interface PtcBinding {
        /**
         * @param argsJson guest 传入的**首个参数**的 JSON 文本（无参时 "null"）；
         *   多参调用是 guest 侧的约定错误，只透传首参（与 DSH 单参绑定同口径）
         * @return JSON 文本回填给 guest（工具的 JSON 结果，或错误说明文本 ——
         *   错误不抛异常，原样回填让模型在 guest 上下文里读到失败原因）
         */
        suspend fun execute(argsJson: String): String
    }

    /** 一轮 guest 执行的结果（编排层 4b-2/4b-3 据此回填工具结果） */
    data class RunOutcome(
        /** guest 返回值的 JSON 文本（undefined/异常时 null —— 与 DSH 的
         *  "undefined 不进上下文" 口径一致，调用方据此决定回填什么） */
        val resultJson: String?,
        /** 失败诊断（JS 异常 stack / 超时说明）；null = 成功 */
        val error: String?,
        /** QuickJS 执行超时命中（evaluationTimeoutMillis 中断） */
        val timeout: Boolean,
        /**
         * guest `console.log/error` 的捕获文本（4b-2）：DSH run_code 结果的 `logs`
         * 数据源。仍同步进 logcat（真机排障通道不撤）。失败/超时路径同样带回——
         * 回填层用它给模型展示「程序死前打印了什么」。
         */
        val logs: List<String> = emptyList(),
    ) {
        val ok: Boolean get() = error == null
    }

    /**
     * 跑一段 guest 程序并等待其完成（含全部 async 工具调用）。
     *
     * 协程取消会中断 JS 执行并从本函数以 [CancellationException] 抛出
     * （quickjs-kt 的 evaluate 可取消）—— 调用方按标准协程语义处理。
     */
    suspend fun run(
        guest: PtcGuest,
        bindings: Map<String, PtcBinding> = emptyMap(),
    ): RunOutcome {
        val quickJs = QuickJs.create(Dispatchers.Default)
        // console 捕获（4b-2）：DSH 把 console 输出作为 run_code 结果的 logs 回填模型；
        // 本引擎同步进 logcat 并带回给调用方（[RunOutcome.logs]）
        val logs = mutableListOf<String>()
        try {
            quickJs.memoryLimit = guest.memoryLimitBytes ?: PtcGuest.DEFAULT_MEMORY_LIMIT_BYTES
            guest.maxStackSize?.let { quickJs.maxStackSize = it }

            // console 绑定（DSH RESERVED_BINDING_GLOBALS 的第一项）：guest 的
            // console.log/error 进 logcat + [RunOutcome.logs]，真机排障与模型回填同源。
            // ⚠️ JS console.log 支持多参数（空格拼接语义），必须全部 join；
            // 2026-12-07 真机事故：agent 写 console.log("loc:", loc) → 我们只抓
            // args[0] → 日志只有 "loc:" → 误判 loc 为空。
            quickJs.define("console") {
                function("log") { args: Array<Any?> ->
                    val line = args.joinToString(" ") { PtcMarshalling.argToJson(it) }
                    Log.i(TAG, "guest: $line")
                    logs.add(line)
                }
                function("error") { args: Array<Any?> ->
                    val line = args.joinToString(" ") { PtcMarshalling.argToJson(it) }
                    Log.w(TAG, "guest error: $line")
                    logs.add(line)
                }
            }

            bindings.forEach { (name, binding) ->
                quickJs.asyncFunction(name) { args: Array<Any?> ->
                    val argsJson = PtcMarshalling.argToJson(args.getOrNull(0))
                    PtcMarshalling.jsonToValue(binding.execute(argsJson))
                }
            }

            val rawSource = guest.source
            val code = toolsNamespacePrelude(bindings.keys) + when (guest.format) {
                PtcFormat.FUNCTION_BODY -> PtcGuestSource.wrapFunctionBody(guest.source)
                PtcFormat.SCRIPT -> guest.source
            }
            Log.i(TAG, "guest eval: sourceLen=${rawSource.length} wrappedLen=${code.length} " +
                "bindings=${bindings.keys}")
            // 超时 = 取消 evaluate 协程（quickjs-kt 经 JS interrupt handler 中断执行）。
            // TimeoutCancellationException 必须先于 CancellationException 捕获：
            // 它是后者的子类，但语义是「本引擎的执行超时」而非「调用方取消」。
            val result: Any? = withTimeout(guest.timeoutMs) {
                quickJs.evaluate<Any?>(code, "ptc-guest.js")
            }
            return RunOutcome(
                resultJson = if (result == null) null else PtcMarshalling.argToJson(result),
                error = null,
                timeout = false,
                logs = logs.toList(),
            )
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "guest evaluation timed out after ${guest.timeoutMs}ms")
            return RunOutcome(
                resultJson = null,
                error = "guest evaluation timed out after ${guest.timeoutMs}ms",
                timeout = true,
                logs = logs.toList(),
            )
        } catch (e: QuickJsException) {
            // ★ 必须把实际执行的代码一并打出来——SyntaxError at line 1 无法定位；
            // 截断前 2000 字符防日志刷屏（DSH run_code 程序上限 128KB，已够排障）。
            val srcPreview = guest.source.take(2000)
            Log.w(TAG, "guest evaluation failed: ${e.message}\nSOURCE_PREVIEW:\n$srcPreview")
            return RunOutcome(
                resultJson = null,
                error = buildString {
                    append(e.message ?: "quickjs error")
                    append("\n-- source preview (first 2000 chars) --\n")
                    append(srcPreview)
                },
                timeout = false,
                logs = logs.toList(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "guest run failed unexpectedly: ${e.message}", e)
            return RunOutcome(
                resultJson = null,
                error = "${e.javaClass.simpleName}: ${e.message}",
                timeout = false,
                logs = logs.toList(),
            )
        } finally {
            runCatching { quickJs.close() }
                .onFailure { Log.w(TAG, "quickjs close failed: ${it.message}") }
        }
    }

    /**
     * `tools` 命名空间前奏（4b-2，DSH binding `{ global: 'tools', functions }` 的等义形）：
     * 绑定注册为**全局 async 函数**（4b-1 验证过的通道），前奏把它们的引用收进一个
     * 冻结的 `tools` 对象——guest 按 DSH 约定 `await tools.<名字>(args)` 调用。
     *
     * ⚠️ **MCP 工具名含 `-`**（如 `mcp__mcp-d6bac7be__bing_search`），JS 对象字面量
     * 的裸标识符键不接受 `-`，必须用字符串键 + globalThis["..."] 引用值。
     * 这是 2026-12-07 真机事故的根因：全量绑定 90+ 个含 MCP 工具时，prelude 本身
     * 就 SyntaxError，guest 代码即使完全合法也会在 ptc-guest.js:1 炸掉。
     */
    private fun toolsNamespacePrelude(bindingNames: Set<String>): String =
        if (bindingNames.isEmpty()) {
            ""
        } else {
            buildString {
                append("globalThis.tools = Object.freeze({")
                bindingNames.forEachIndexed { i, name ->
                    if (i > 0) append(", ")
                    // 字符串键总是合法；值通过 globalThis["name"] 取全局绑定
                    append('"').append(name).append('"')
                    append(": globalThis[").append('"').append(name).append('"').append(']')
                }
                append("});\n")
            }
        }
}
