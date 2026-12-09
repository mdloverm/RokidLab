package com.rokidlab.phone.ai.approval

/**
 * 「本轮允许」的**进程内记忆**（P0-B 2026-12-06 三档授权补齐）。
 *
 * ## 是什么
 * 用户在工具确认弹窗点「本轮允许」时，把该工具名登记到这里。之后同一进程内
 * [RememberedApprovalGuard] 自动放行 —— 直到进程重启自然清除。
 *
 * ## 为什么需要（对标大厂 AgentLab 评估）
 * 此前授权只有两档：允许一次 / 总是允许。「总是允许」是跨会话持久化（prefs），
 * 用户不敢随便点；允许一次又反复被问，体验折中成"全点允许"让审批流退化成仪式。
 * 「本轮允许」填补了中间档 —— "这个任务里再调它都不用问了"，给高频重复操作
 * （连装三个包、连续删临时文件）一个不会让用户后悔的放行档位。
 *
 * ## 为什么不做真正的会话级（对话结束清除）
 * AiConversationService 没有会话生命周期钩子（对话是长驻的、用户切出去再回来还在），
 * 新对话是切 conversationId 不是销毁进程。进程内 singleton 是最省改动的实现，
 * 用户也不会指望"App 重启后之前的本轮允许还生效" —— 那个语义由
 * [ApprovedToolMemory]（prefs 持久化）承载。
 *
 * ## 与 [ApprovedToolMemory] 的关系
 * [RememberedApprovalGuard.evaluate] 依次查两者：先查 session（进程内），再查 prefs 持久化。
 * 「总是允许」写入 ApprovedToolMemory；「本轮允许」只写这里；两者互不影响。
 */
object SessionApprovedToolMemory {

    /** 进程内活集合（mutableSetOf 轻量；高并发下 ConcurrentHashMap 更安全但审批线程不会同时写同一 key） */
    private val names = mutableSetOf<String>()

    /** 登记一次「本轮允许」（幂等） */
    fun add(toolName: String) {
        names.add(toolName)
    }

    /** 该工具是否已被本次进程「本轮允许」 */
    fun contains(toolName: String): Boolean = names.contains(toolName)

    /** 显式清空（测试用；App 进程重启自然归零，线上无调用方） */
    internal fun resetForTest() {
        names.clear()
    }
}
