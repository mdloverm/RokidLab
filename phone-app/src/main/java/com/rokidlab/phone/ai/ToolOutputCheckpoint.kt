package com.rokidlab.phone.ai

/**
 * 工具输出的**压缩存档**（阶段三 3b 补齐版，2026-12-01；升级改造前的
 * [ToolRegistry] 丢弃式截断 `truncateToolOutput`）。
 *
 * ## 解决什么
 *
 * 改造前超限输出（>4000 字符）只留开头 1500 字符预览，**其余部分永久丢失**：
 * dumpsys/df/run_shell 的关键报错常在输出中后段，模型看不到就只能"如实说没拿到"，
 * 下轮往往原样重跑同一命令再截断一次（白烧 token）。
 *
 * 3b 后（对齐 DSH「大输出落盘留 digest」）：
 *  1. **头 + 尾双预览**进消息 —— 开头是结论区、结尾是报错区，两头的证据都保住；
 *  2. **全文落盘**（调用方存入 `filesDir/tool_outputs/<file>`）——
 *     模型可经 `read_text_file(scope="tool_outputs")` 按需回读，用户不丢数据；
 *  3. 预览消息自带存档文件名与回读指引，模型不需要猜。
 *
 * 纯 JVM：判断与文本构造全在这里（可单测），落盘/清理由调用方（AiConversationService）
 * 执行 —— 组件不碰 Android API。
 */
object ToolOutputCheckpoint {

    /** 超过此长度触发存档（与改造前 TOOL_OUTPUT_MAX_CHARS 同值，行为分界不变） */
    const val DEFAULT_MAX_CHARS = 4000

    /** 头部预览长度（与改造前 previewChars 同值：开头结论区） */
    const val DEFAULT_HEAD_CHARS = 1500

    /** 尾部预览长度：报错与统计常在输出末尾（dumpsys 摘要段/命令 stderr 尾行） */
    const val DEFAULT_TAIL_CHARS = 240

    /** 存档文件的单文件上限（防御：工具失控返回巨型输出时不无限写盘） */
    const val MAX_ARCHIVE_BYTES = 1L * 1024 * 1024

    /** 存档目录内的文件数上限（写入前由调用方清理最旧的） */
    const val MAX_ARCHIVE_FILES = 50

    /**
     * 一次存档裁决（纯函数）。
     *
     * @param raw 工具原始输出
     * @param toolName 工具名（进存档文件名，便于人/模型识别来源）
     * @param seq 存档序号（调用方注入的单调计数/时间戳 —— 组件不做 IO 拿不到时钟，
     *   注入后文件名确定、可测）
     * @return null = 未超限原样回填；非 null = 用 [Checkpointed.message] 回填消息，
     *   并把 [Checkpointed.fullText] 写入存档目录下的 [Checkpointed.fileName]
     */
    fun prepare(
        raw: String,
        toolName: String,
        seq: Long,
        maxChars: Int = DEFAULT_MAX_CHARS,
        headChars: Int = DEFAULT_HEAD_CHARS,
        tailChars: Int = DEFAULT_TAIL_CHARS,
    ): Checkpointed? {
        if (raw.length <= maxChars) return null
        val fileName = fileNameFor(toolName, seq)
        val head = raw.take(headChars)
        val tail = if (raw.length > headChars + tailChars) raw.takeLast(tailChars) else ""
        // 头尾相接（输出只比 head 略长时 tail 为空，避免重复展示同一段）
        val message = buildString {
            append(head)
            append("\n\n…（工具输出过长已截断：开头 ")
            append(headChars).append(" 字符，全文共 ").append(raw.length).append(" 字符）")
            if (tail.isNotEmpty()) {
                append("\n…\n").append(tail).append("\n（以上为结尾 ").append(tailChars).append(" 字符）")
            }
            append("\n\n📄 完整输出已存档：tool_outputs/").append(fileName)
            append("（需要中段内容时用 read_text_file，scope=\"tool_outputs\" 回读；")
            append("不要原样重跑同一命令 —— 先用更精确的参数缩小输出）")
        }
        return Checkpointed(message = message, fileName = fileName, fullText = raw, rawLength = raw.length)
    }

    /** 存档文件名（确定性：工具名消毒 + 序号；同名冲突由调用方的序号单调性规避） */
    fun fileNameFor(toolName: String, seq: Long): String {
        val safe = toolName.trim().replace(Regex("[^\\w-]"), "_").take(40).ifBlank { "tool" }
        return "out-$safe-$seq.txt"
    }

    /** 裁决结果：[message] 回填进模型消息，[fullText] 由调用方落盘 */
    data class Checkpointed(
        val message: String,
        val fileName: String,
        val fullText: String,
        val rawLength: Int,
    )
}
