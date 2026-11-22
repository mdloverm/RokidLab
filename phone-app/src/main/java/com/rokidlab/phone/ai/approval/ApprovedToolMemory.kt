package com.rokidlab.phone.ai.approval

/**
 * 「总是允许」的**按工具记忆**（2026-11-22 审批卡升级，对标 Codex 的 allowlist）。
 *
 * ## 解决什么
 *
 * 对话里反复触发的同一类确认（连装三个包、连续删临时文件）每次都要点头，
 * 用户烦了就会**不假思索地全点允许** —— 审批流退化成仪式。给确认弹窗加一个
 * 「总是允许」选项：用户对**某个工具**授权一次，之后 [RememberedApprovalGuard]
 * 显式放行（终止 guard 链，不再进确认）。
 *
 * ## 为什么记录的是**工具名**而不是单次动作
 *
 * 确认弹窗没有上下文让用户逐条授权"这条命令"（那是 ShellStageGuard 分阶段审批
 * 的职责，且 `run_shell` 的危险是**逐命令判定**的 —— 按工具放行 run_shell 等于
 * 把阶段保护整体买断）。所以记忆粒度 = 工具，且 `run_shell` **不可记忆**
 * （[canRemember]），分阶段审批永远逐次问。
 *
 * ## 存储
 *
 * [backing] 由 App 侧（`LabApplication.onCreate`）绑定为 prefs 支撑的活集合 ——
 * 写入即落盘，重启不丢。未绑定时（JVM 单测）退化为进程内存集。
 * 集合**有界性靠不依赖**：能进记忆的工具屈指可数（外部副作用工具就十来个），
 * 不需要容量治理。
 */
object ApprovedToolMemory {

    private const val PREFS_NAME = "tool_approval_memory"
    private const val KEY_TOOLS = "always_allow_tools"

    /**
     * prefs 支撑的活集合（App 启动时绑定；写入由 [add] 收口）。
     * null = 未绑定（JVM 单测/极早期），退化为 [memory]。
     */
    @Volatile
    internal var backing: MutableSet<String>? = null

    /** 未绑定 prefs 时的内存后备（仅单测使用） */
    private val memory = mutableSetOf<String>()

    private val names: MutableSet<String> get() = backing ?: memory

    /** 该工具是否已被用户「总是允许」 */
    fun contains(toolName: String): Boolean = names.contains(toolName)

    /** 记录一次「总是允许」（幂等；绑定过 prefs 时同步落盘） */
    fun add(toolName: String) {
        names.add(toolName)
    }

    /**
     * 该工具是否**允许被**「总是允许」。
     *
     * 唯一排除 `run_shell`：它的危险在**单条命令**层面（分阶段审批逐条判定），
     * 按工具放行会把那道保护整体买断 —— 用户说"总是允许"针对的是
     * "装包/发短信"这类**工具级**重复确认，不是"以后随便删文件"。
     */
    fun canRemember(toolName: String): Boolean =
        toolName != com.rokidlab.phone.ai.tools.ShellToolProvider.TOOL_RUN

    /**
     * App 侧绑定（`LabApplication.onCreate` 调用一次）：prefs 支撑、写入即落盘。
     *
     * 用覆写 [MutableSet.add] 的活集合而不是"读-改-写回"：记忆写入发生在
     * 确认回执路径（多线程可能并发），活集合让"读改写竞态丢一次记录"不可能发生。
     */
    fun bindPrefs(prefs: android.content.SharedPreferences) {
        val stored = prefs.getStringSet(KEY_TOOLS, emptySet()) ?: emptySet()
        backing = object : LinkedHashSet<String>(stored) {
            override fun add(element: String): Boolean {
                val added = super.add(element)
                if (added) prefs.edit().putStringSet(KEY_TOOLS, this).apply()
                return added
            }
        }
    }

    /** prefs 名称（LabApplication 取 SharedPreferences 用） */
    const val PREFS_FILE: String = PREFS_NAME

    /** 仅测试用：清空并解除绑定 */
    internal fun resetForTest() {
        backing = null
        memory.clear()
    }
}
