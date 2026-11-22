package com.rokidlab.phone.ai

/**
 * 长任务完成通知的**判定与摘要**（纯 JVM，2026-11-22 DSH 借鉴项）。
 *
 * ## 解决什么
 *
 * Agent 跑长任务（全网调研、批量文件处理）时用户常切去干别的 —— 回来才发现
 * 十几分钟前就已经跑完了。对标 DSH 的 "后台长任务完成通知"：回合落地时若
 * **耗时超过阈值**且**用户不在前台**，补一条系统通知 + 眼镜端一行摘要。
 *
 * ## 判定口径（[shouldNotify]）
 *
 * 三个条件缺一不可：
 *  1. **耗时 ≥ [THRESHOLD_MS]**：闲聊一两秒的轮次通知是骚扰；60s 对齐"值得离开
 *     一下"的任务体感（发个邮件回来还没完的量级）。
 *  2. **App 在后台**：在前台的用户正盯着聊天窗口，回复流式可见，通知纯噪音。
 *     前后台判定走 [com.rokidlab.phone.permission.AppForegroundTracker]（调用方传入）。
 *  3. **回合成功**：失败轮的错误已由回复链路的失败气泡/状态行给出，且失败多为
 *     秒级（连接错误），轮不到"长任务"的体感。完成通知只认成功。
 *
 * ## 为什么判定独立成纯 JVM 组件
 *
 * 通知的落点（AiConversationService.settledResult）在 Android 世界里，但判定本身
 * （阈值 / 前后台 / 成败的组合逻辑）和耗时格式化是可以单测的决策 —— 按项目纪律
 * 拆出来配 JVM 测试，落点只做"调用判定 + 弹通知"的编排。
 */
object LongTaskNotifier {

    /**
     * 「长任务」的耗时阈值（毫秒）。60s：比一次普通问答长一个量级、
     * 又短到不至于漏掉"去倒杯水"级别的等待。
     */
    const val THRESHOLD_MS = 60_000L

    /** 是否该发完成通知（口径见类文档，三个条件缺一不可） */
    fun shouldNotify(durationMs: Long, appInForeground: Boolean, success: Boolean): Boolean =
        success && !appInForeground && durationMs >= THRESHOLD_MS

    /**
     * 耗时摘要（语言无关，`m:ss` / `h:mm:ss`）。
     *
     * 刻意不用"X 分 X 秒"之类的带字文案：这段会同时出现在**系统通知正文**与
     * **眼镜端摘要行**里，走 stringResource 占位符拼接的话，纯 JVM 组件就得
     * 反过来依赖 Android 资源 —— 数字与冒号不依赖语言包，格式自解释。
     */
    fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
