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
            "程序的 console 输出会作为 run_code 的结果回给你（return 的值不会回——" +
            "想给模型的结论必须 console.log 出来）。" +
            "多步任务的**第一步**（在其它任何 run_code 之前）必须先调用 " +
            "`await tools.update_plan({steps:[{title:'步骤',status:'pending'},...]})` " +
            "建立 2~6 步计划，并在每步完成/核实后更新状态；只要需要两个以上动作或工具配合" +
            "（例如「查天气再写诗配图」「生成代码并运行验证」「先查资料再操作设备」）就算多步任务，" +
            "不要跳过计划直接开干——计划会实时显示到眼镜过程卡并落任务单。单次查询/闲聊不用建计划。"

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
                    "程序的 console 输出会作为本工具的结果回给你；return 的值只在程序内有效、不会回给你" +
                    "——想给模型的结论必须 console.log 出来。" +
                    "运行环境：可用 setTimeout（如 `await setTimeout(3000)` 等待 3 秒、" +
                    "或 `await new Promise(r=>setTimeout(r,3000))`）、console.log/info/warn/error、JSON、" +
                    "Promise/async-await、btoa/atob；不支持 setInterval（需轮询请用 for/while 循环 + await setTimeout）。" +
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
                                "需要回给模型的结论请 console.log，return 的值不会回给你）。",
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
     * 程序内子派发的**每分钟额度**（4b-3，DSH `maxSubCallsPerMinute` 同名同值：
     * `z.natural().min(1).default(1024)`）。1024/min 是宽松兜底而非常态限制 ——
     * 正常程序不会在一个超时预算里发上千次子调用，触顶即失控（循环写错了）。
     */
    const val MAX_SUB_CALLS_PER_MINUTE = 1024

    /**
     * 程序内允许的子派发总数（DSH 同款公式：`floor(timeoutMs / 60_000 × 额度)`）。
     *
     * 额度随**程序超时预算**伸缩：60s 缺省程序 = 1024 次，120s = 2048 次，
     * 1s = 17 次 —— 短预算的程序配小额度，防「1 秒预算发 1024 次派发」这种
     * 预算与行为不匹配的失控形态。
     */
    fun maxSubCalls(timeoutMs: Long): Long =
        Math.floor(timeoutMs / 60_000.0 * MAX_SUB_CALLS_PER_MINUTE).toLong()

    /**
     * [PtcEngine.RunOutcome] → 回填给模型的文本（**discardCompletion 语义**，4b-3 对齐
     * DSH：runtime spec 的 `discardCompletion: true` + `renderRunOutput`）。
     *
     *  - 成功：**只回 console 输出**（logs）—— 程序 return 值刻意不进模型历史。
     *    理由（DSH 的设计意图）：return 值没有墙钟/体积约束，guest 可以 return 任意大的
     *    结构，全量回灌等于绕过工具输出的存档纪律；程序里真正值得给模型的信息应由
     *    guest 主动 `console.log` 出来（DSH 侧对应 `inspect(...)` 语义）。这是 4b-2
     *    「回填 logs + [return]」的收口：当时刻意未对齐，留给本阶段；
     *  - 失败/超时：`code run failed: <诊断>` + 已捕获输出（模型可据此在下一轮修正程序）；
     *  - 成功且无任何输出：明确占位并引导模型产出（否则模型不知道程序"跑没跑"；
     *    DSH 同款占位 `(run_code completed with no output)`）。
     */
    fun toolResult(outcome: PtcEngine.RunOutcome): String {
        val logsText = outcome.logs.joinToString("\n")
        return if (outcome.ok) {
            if (logsText.isEmpty()) {
                "（run_code 已完成：无 console 输出。如需产出请用 console.log 输出结果，" +
                    "程序 return 的值不会回给你）"
            } else {
                logsText
            }
        } else {
            buildString {
                append("code run failed: ${outcome.error}")
                if (logsText.isNotEmpty()) append("\nCaptured output:\n").append(logsText)
            }
        }
    }
}
