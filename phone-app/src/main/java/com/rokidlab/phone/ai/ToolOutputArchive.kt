package com.rokidlab.phone.ai

import java.io.File

/**
 * 工具输出的**落盘存档**（3c 抽共享，2026-12-01；逻辑原为 AiConversationService 私有）。
 *
 * 3b 在主循环建立了「超限输出头尾双预览 + 全文落盘 `tool_outputs` 回读」的存档语义；
 * 3c 把存档这一半抽成独立组件，让**子代理两侧出口**复用同一套 ——
 *  1. 子代理**结论**回传主上下文超限时全文落盘，主代理可 `read_text_file(scope="tool_outputs")`
 *     回读完整结论（改造前是盲切丢头尾之外的原文，永久丢失）；
 *  2. 子代理**内层工具输出**超限时不再丢弃式截断，落盘后主/子代理都能回读
 *     （改造前报错在中后段时子代理只能换参数原样重跑）。
 *
 * 只做 IO 与清理（目录由调用方给定）；「是否需要存档、消息怎么拼」归 [ToolOutputCheckpoint]。
 * 主循环与子代理共用同一目录 ⇒ 回读通道（read_text_file）对两者是同一条。
 */
object ToolOutputArchive {

    private const val DIR_NAME = "tool_outputs"

    /** App 私有存档目录（filesDir/tool_outputs）：主循环与子代理共用，回读通道统一 */
    fun dirFor(filesDir: File): File = File(filesDir, DIR_NAME)

    /**
     * 把一次存档裁决写入 [dir]，写前清理超量旧档（保留最新 [ToolOutputCheckpoint.MAX_ARCHIVE_FILES] 个）。
     * 存档是「按需回读」的临时层不是永久记录：超量删最旧。
     * 任何失败都向上抛给调用方处理（调用方应降级为「没存上」——预览消息已带截断说明，不影响本轮）。
     */
    fun archive(dir: File, c: ToolOutputCheckpoint.Checkpointed) {
        dir.mkdirs()
        val olds = dir.listFiles()?.sortedBy { it.lastModified() }.orEmpty()
        val over = olds.size - ToolOutputCheckpoint.MAX_ARCHIVE_FILES
        if (over >= 0) {
            olds.take(over + 1).forEach { it.delete() }
        }
        val f = File(dir, c.fileName)
        // 字节上限（防失控输出无限写盘）：超限硬截（存档是第二份，头尾预览已进消息）
        val bytes = c.fullText.toByteArray(Charsets.UTF_8)
        val capped = if (bytes.size > ToolOutputCheckpoint.MAX_ARCHIVE_BYTES) {
            bytes.take(ToolOutputCheckpoint.MAX_ARCHIVE_BYTES.toInt()).toByteArray()
        } else {
            bytes
        }
        f.writeBytes(capped)
    }
}
