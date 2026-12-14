package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 桌宠/插件的模型来源**结构契约**（2026-12-13）。
 *
 * ## 为什么需要它
 * 「桌宠用哪个模型」是一个**没有编译期约束的语义**：写成 `AiConfigResolver.global(ctx)`
 * 或 `effectiveForCurrentSession(ctx)` 都能编译、都能返回一份看起来正常的配置，
 * 只有用户真机上点一下才发现"我在分组里换了模型，桌宠还是旧的"。
 * 这类漂移已经发生过两次（2026-10-19 删分组覆盖、2026-12-12 只接角色派活），
 * 单测全绿也拦不住 —— 只能用源码契约钉住"入口只能有一个"。
 *
 * ## 判据
 * 1. 桌宠与插件桥的配置读取必须走**同源入口**，两种合法形态：
 *    ① 直接 `AiConfigResolver.effectiveForCurrentSession(`（含分组）；
 *    ② 经 `DshPetHostBridge.chatConfig(` / `balanceConfig(`（背后就是①，间接合法）。
 * 2. 这些文件里**不允许**出现 `AiConfigResolver.global(` / `.online(` 当作配置来源 ——
 *    否则就是"绕过分组"，正是这次要防的形态。
 *
 * ⚠️ 判据刻意不要求"每个文件都直接调 effectiveForCurrentSession"：插件桥本来就该复用
 * 桌宠桥的 `chatConfig`（一处判"可不可用"、一处判"能不能查余额"，别长出第二份）。
 * 第一次写这条契约时把它写成了"每个文件必须直接出现"，被自己的测试纠正了 ——
 * 契约要钉**语义**（不绕过分组），不是钉**写法**（必须直接调某函数）。
 *
 * ⚠️ 只用 `online` 的合法场景（设置页表单回填、下发眼镜端）在 **AI 配置域内**，
 * 不在桌宠/插件桥里，所以本契约只管这几个文件，不去约束别的模块。
 */
class DshPetModelSourceContractTest {

    /** 桌宠桥 + 插件 ctx 三座位：都是"没有 session 实例、只有 Context"的消费方。 */
    private val BRIDGE_FILES = listOf(
        "java/com/rokidlab/phone/store/DshPetHostBridge.kt",
        "java/com/rokidlab/phone/store/DshCtxServiceBridge.kt",
    )

    /** 允许的"同源"痕迹：直接走含分组出口，或复用桌宠桥已收口的那两个函数。 */
    private val SAME_SOURCE = listOf(
        "effectiveForCurrentSession(",
        "DshPetHostBridge.chatConfig(",
        "DshPetHostBridge.balanceConfig(",
        "chatConfig(ctx)",
        "balanceConfig(ctx)",
    )

    @Test
    fun `桌宠与插件桥的模型配置必须走含分组的唯一出口`() {
        BRIDGE_FILES.forEach { rel ->
            val src = read(rel)
            assertTrue(
                "[$rel] 必须走同源入口（effectiveForCurrentSession 或 DshPetHostBridge.chatConfig），" +
                    "否则模型会停留在全局那家",
                SAME_SOURCE.any { src.contains(it) },
            )
            // 不允许直接读全局档当作配置来源：那等于绕过分组
            val globalHits = Regex("""AiConfigResolver\.global\(""").findAll(src).count()
            assertEquals(
                "[$rel] 不允许把 AiConfigResolver.global( 当作配置来源（会绕过分组）",
                0,
                globalHits,
            )
            val onlineHits = Regex("""AiConfigResolver\.online\(""").findAll(src).count()
            assertEquals(
                "[$rel] 不允许把 AiConfigResolver.online( 当作配置来源（会绕过分组）",
                0,
                onlineHits,
            )
        }
    }

    /**
     * 「跟随分组」不能靠调用方自觉：桥的公开入口必须是 [DshPetHostBridge.chatConfig] /
     * [DshPetHostBridge.balanceConfig]。它们背后是同一个 effective 出口，
     * 因此这条断言等价于"三条能力（对话/碎碎念/余额）用同一份模型"。
     */
    @Test
    fun `对话与余额共用同一份有效配置入口`() {
        val src = read("java/com/rokidlab/phone/store/DshPetHostBridge.kt")
        val chat = fnBody(src, "fun chatConfig(")
        val balance = fnBody(src, "fun balanceConfig(")
        assertTrue(
            "chatConfig 必须走 effectiveForCurrentSession",
            chat.contains("effectiveForCurrentSession("),
        )
        assertTrue(
            "balanceConfig 必须走 effectiveForCurrentSession（余额不能停留在全局那家）",
            balance.contains("effectiveForCurrentSession("),
        )
    }

    private fun read(rel: String): String = File(findSourceSet(), rel).readText(Charsets.UTF_8)

    /** 取一个函数的函数体（到下一个同缩进的 `}` 为止，够用且不依赖解析器）。 */
    private fun fnBody(src: String, declMark: String): String {
        val start = src.indexOf(declMark)
        assertTrue("找不到函数声明 [$declMark]", start >= 0)
        val end = src.indexOf("\n    }", start)
        assertTrue("找不到函数体结束符 [$declMark]", end > start)
        return src.substring(start, end)
    }

    /** 与 AiMainLoopContractTest 同一套向上定位策略（工作目录可能是模块目录或仓库根）。 */
    private fun findSourceSet(): File {
        val anchor = "java/com/rokidlab/phone/store/ChatGroupStore.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, anchor).isFile) return dir          // 已在 src/main
            if (File(dir, "phone-app/src/main/$anchor").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $anchor from ${System.getProperty("user.dir") ?: "."}")
    }
}
