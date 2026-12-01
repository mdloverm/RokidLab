package com.rokidlab.phone.ai

import org.json.JSONObject

/**
 * 私有协议适配器接缝（2026-11-29，为 Trae 引入）。
 *
 * 背景：Lab 的主链路（[OpenAiService] + [SseStreamAccumulator]）是按 **OpenAI 标准协议**
 * 写的：请求体是 `{model, messages, stream, tools…}`，响应是 `data: {choices:[{delta}]}`。
 * 但有些上游（如 Trae SOLO）：
 *  - 端点不是 `{base}/chat/completions`，而是私有路径；
 *  - 请求体要求 `function` / `config_name` 字段、`content` 必须是 `[{type,text}]` 数组、
 *    `tools[].function.parameters` 必须是 **JSON 字符串**而不是对象；
 *  - 响应 SSE 用 `event:output` 声明事件、`data:{"response":…}` 承载增量。
 *
 * 与其在下游到处写 `if (isTrae)`，不如把「差异」收口成一个适配器：
 * 命中私有协议时注入实现，[OpenAiService] 只在三处调用它（端点/请求体/SSE 行），
 * 累积器与上层主循环完全无感。默认 `null` = 标准 OpenAI 协议，逐字等于改造前行为。
 *
 * 约定：实现必须是**无状态可重入**的（每次流式请求 new 一个，见 [OpenAiService]），
 * 否则重试/并发会串事件。
 */
interface ChatProtocolAdapter {

    /**
     * 本次请求真正的 URL（覆盖 `{base}/chat/completions` 的默认拼接）。
     * @param baseUrl 配置里的 baseUrl（已 trimEnd('/')）
     */
    fun endpoint(baseUrl: String): String

    /**
     * 请求体改写：OpenAI 标准体 → 上游私有体。返回新对象（不要原地改传进来的）。
     * 上游无法解析时应原样返回，让请求照发、由上游给出真实错误。
     */
    fun rewriteRequestBody(body: JSONObject): JSONObject

    /**
     * SSE 行翻译：喂一行上游原文，返回 0~N 条**OpenAI 标准** `data:` 行
     * （交给 [SseStreamAccumulator.onSseLine]）。空列表 = 这行无需向下游传递。
     *
     * 实现需自行缓存 `event:` 之类的跨行状态（同一实例只在一次请求内使用）。
     * 上游明确报错时抛 [UpstreamProtocolException]，让上层拿到可行动的 message。
     */
    fun translateSseLine(line: String): List<String>
}

/** 私有协议上游的显式错误（如 Trae `event:error` 的 code/message） */
class UpstreamProtocolException(
    val code: Int,
    message: String,
) : Exception(if (code > 0) "[$code] $message" else message)
