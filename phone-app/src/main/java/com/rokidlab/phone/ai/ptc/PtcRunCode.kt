package com.rokidlab.phone.ai.ptc

import org.json.JSONArray
import org.json.JSONObject

/**
 * **run_code 直调工具与 PTC_ONLY 提示词段**（阶段四 4b-2，2026-12-01）。
 *
 * DSH 语义对齐（`core/tool-executor-ptc`，源码 `d:\rokidapp\.tmp_dsh\deepseek-harness`）：
 *  - **`run_code` 是模型唯一能直接调用的工具**（DSH `RUN_CODE_NAME`）——直接调用其他任何
 *    工具都会失败，所有工具只能在程序内 `await tools.<名字>(args)` 到达（DSH 的
 *    `reject: name !== RUN_CODE_NAME → ToolNotFoundError`）；
 *  - **提示词两段**：[PTC_ONLY_INSTRUCTION]（DSH 的 `tools:ptc-only` 段）+ SDK 工具声明段
 *    （DSH 的 `tools:sdk` 段，渲染见 [PtcSdkRenderer]）；
 *  - **run_code 参数面**：`code`（程序体，function-body 格式）+ `description`（一句话用途，
 *    过程卡片标签）必填（DSH 同款）；可选 `timeoutMs`——DSH 由部署上限钳制，本实现钳制到
 *    [MIN_TIMEOUT_MS]/[MAX_TIMEOUT_MS]（防模型写出超长预算绕过轮次预算）。
 *
 * 纯 JVM（org.json），可单测。模型可见文本（提示词段 / schema 描述 / 结果回填）与既有
 * 工具结果文案同一纪律：不进 strings.xml——它们不是 UI 文案。
 */
object PtcRunCode {

    /** PTC 模式唯一具名工具（DSH `RUN_CODE_NAME` 同名） */
    const val RUN_CODE_NAME = "run_code"

    /** 模型直调 `timeoutMs` 的钳制下限：非正数一律忽略（防 0/负数变相关闭超时） */
    const val MIN_TIMEOUT_MS = 1_000L

    /** 钳制上限：轮次预算之外再兜一层程序级上限（[PtcGuest.DEFAULT_TIMEOUT_MS] 的 2 倍） */
    const val MAX_TIMEOUT_MS = 120_000L

    /**
     * PTC_ONLY 提示词段（DSH `PTC_ONLY_INSTRUCTION` 的中文等义形）。
     *
     * DSH 原文："`run_code` is the only tool you can call directly — a tool call naming
     * any other tool fails. Reach every tool the SDK declares below from inside the program."
     * 本段与 OpenAiService 既有系统提示同为中文（提示词语言一致性），语义逐条对应。
     */
    const val PTC_ONLY_INSTRUCTION =
        "run_code 是你唯一能直接调用的工具——直接调用其他任何工具都会失败。" +
            "所有工具请在 run_code 程序内以 `await tools.<名字>(参数)` 调用（声明见下方工具清单），" +
            "程序的 console 输出与 return 返回值会作为 run_code 的结果回给你。"

    /** run_code 的工具 Schema（模型直调面；装配侧 PTC 轮只下发这一条） */
    fun schema(): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", RUN_CODE_NAME)
            put(
                "description",
                "编写并执行一段 JavaScript 程序（ES2020，async 函数体格式，可顶层 await/return）。" +
                    "程序内以 `await tools.<名字>(参数)` 调用系统声明的全部工具，适合一次程序里" +
                    "批量/组合/循环调用多个工具的场景（比逐个直调工具更快更省）。" +
                    "必填参数：code（程序体）、description（一句话用途）；可选 timeoutMs（程序整体墙钟超时毫秒数）。",
            )
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("code", JSONObject().apply {
                        put("type", "string")
                        put(
                            "description",
                            "程序体：一个 async 函数的函数体（可顶层 await 与 return，" +
                                "return 的值会成为程序结果）。",
                        )
                    })
                    put("description", JSONObject().apply {
                        put("type", "string")
                        put("description", "这个程序做什么的一句话简述（显示在过程卡片上）。")
                    })
                    put("timeoutMs", JSONObject().apply {
                        put("type", "number")
                        put(
                            "description",
                            "程序整体超时（毫秒，含程序内的工具调用等待）；" +
                                "缺省 ${PtcGuest.DEFAULT_TIMEOUT_MS}，上限 $MAX_TIMEOUT_MS。",
                        )
                    })
                })
                put("required", JSONArray(listOf("code", "description")))
            })
        })
    }

    /** 解析结果 */
    sealed interface Parsed {
        /** 合法：guest 程序请求（timeoutMs 已钳制） */
        data class Ok(val guest: PtcGuest) : Parsed

        /** 非法：直接回给模型的错误文本（确定性失败，模型须修正参数后重发） */
        data class Invalid(val message: String) : Parsed
    }

    /**
     * 解析 run_code 直调参数 → guest 程序请求。
     *
     * `code`/`description` 必填非空；`timeoutMs` 非正数忽略（回落引擎缺省），越界钳制到
     * [MIN_TIMEOUT_MS]/[MAX_TIMEOUT_MS]，缺省用 [PtcGuest.DEFAULT_TIMEOUT_MS]。
     */
    fun parseArgs(argsJson: String): Parsed {
        val args = if (argsJson.isBlank()) {
            return Parsed.Invalid(
                "run_code 缺少参数：code（程序体）与 description（一句话用途）为必填。",
            )
        } else {
            runCatching { JSONObject(argsJson) }.getOrNull()
        }
        if (args == null) {
            return Parsed.Invalid("run_code 的参数不是合法 JSON，无法解析出程序体。请修正后重发。")
        }
        val code = args.optString("code").trim()
        if (code.isEmpty()) {
            return Parsed.Invalid(
                "run_code 缺少 code（程序体）。程序体是一个 async 函数的函数体，" +
                    "可顶层 `await tools.<名字>(参数)` 与 return。",
            )
        }
        val description = args.optString("description").trim()
        if (description.isEmpty()) {
            return Parsed.Invalid("run_code 缺少 description（一句话用途）。请补一句这个程序做什么的简述。")
        }
        val timeoutMs = when (val raw = args.opt("timeoutMs")) {
            is Number -> if (raw.toLong() <= 0) {
                PtcGuest.DEFAULT_TIMEOUT_MS
            } else {
                raw.toLong().coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
            }
            else -> PtcGuest.DEFAULT_TIMEOUT_MS
        }
        return Parsed.Ok(
            PtcGuest(source = code, format = PtcFormat.FUNCTION_BODY, timeoutMs = timeoutMs),
        )
    }

    /** 子派发 callId（DSH 同款 `${外层callId}:ptc:${序号}`） */
    fun subCallId(outerCallId: String, seq: Int): String = "${outerCallId}:ptc:$seq"

    /**
     * [PtcEngine.RunOutcome] → 回填给模型的文本。
     *
     *  - 成功：console 输出（[PtcEngine.RunOutcome.logs]）+ 程序返回值（`[return]` 前缀）；
     *    两者皆无时给出明确占位并引导模型产出（否则模型不知道程序"跑没跑"）；
     *  - 失败/超时：`code run failed: <诊断>` + 已捕获输出（模型可据此在下一轮修正程序）。
     *
     * ⚠️ 与 DSH 的 `discardCompletion` 语义（只回填 logs、返回值不进历史）刻意未对齐——
     * 本阶段回填「logs + 返回值」，对齐工作在 4b-3。
     */
    fun toolResult(outcome: PtcEngine.RunOutcome): String {
        val logsText = outcome.logs.joinToString("\n")
        return if (outcome.ok) {
            val parts = buildList {
                if (logsText.isNotEmpty()) add(logsText)
                if (outcome.resultJson != null) add("[return] ${outcome.resultJson}")
            }
            if (parts.isEmpty()) {
                "（run_code 已完成：无 console 输出、无返回值。如需产出请 return 结果或 console.log）"
            } else {
                parts.joinToString("\n")
            }
        } else {
            buildString {
                append("code run failed: ${outcome.error}")
                if (logsText.isNotEmpty()) append("\nCaptured output:\n").append(logsText)
            }
        }
    }
}
