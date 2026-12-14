package com.rokidlab.phone.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 输入栏供应商图标（「这一轮到底用哪家」的唯一可视化）的**刷新时机**结构契约。
 *
 * ## 为什么需要它
 * 同一个用户可见 bug 报过**两次**，两次都不是算错而是「算得对，但没人再算一遍」：
 *   1. 2026-12-13 第一次：图标取的是 `getAiConfig()`（全局档），分组会话里画的永远是
 *      全局那家 → 口径改成 `getEffectiveChatAiConfig()`（分组压全局）。
 *   2. 2026-12-13 第二次（用户原话「我进新分组后下面的还是全局的模型」）：口径改了，
 *      但 `refreshActiveProvider()` 的触发点只有「App 启动 / 设置页关闭 / 面板换供应商」，
 *      **切会话不在其中** → 进组后图标停在进组前那次计算的结果上。
 *
 * 这两次都**编译通过、单测全绿、数据层和主循环全对**（`AiTurnPreparation` 用的就是
 * 分组模型），只有真机点进去才看得见。所以只能把「时机」也钉成契约：
 * 计算函数挂在什么键上，是这段代码唯一的正确性来源。
 *
 * ## 判据（钉语义，不钉写法）
 * 1. 存在一个 `LaunchedEffect(...)` 体内调用 `refreshActiveProvider()` —— 计算必须被驱动；
 * 2. 该 effect 的键**必须**含 `ChatStateHolder.currentSessionId` —— 否则切会话（含从分组
 *    列表进入该组对话）不会重算；
 * 3. 不允许出现 `LaunchedEffect(Unit) { refreshActiveProvider() }` —— 这正是第二次 bug
 *    的形态（只在首帧算一次）。允许同时有别的键，但"只靠 Unit"必须消失。
 *
 * ⚠️ 刻意不要求键里含 `groups` 的**具体写法**：`groups.toList()` / `groups.size` /
 * 派生 sig 都合法，只要是快照读即可（当前实现用 `toList()`）。钉死了会变成"改实现就红"，
 * 那不是契约要保护的东西。
 */
class ChatProviderIconSourceContractTest {

    private val CHAT_SCREEN = "java/com/rokidlab/phone/store/ChatScreen.kt"

    /** `refreshActiveProvider()` 的计算主体（口径那一半）。 */
    @Test
    fun `图标口径必须与主循环同源（分组压全局）`() {
        val src = read(CHAT_SCREEN)
        val body = fnBody(src, "fun refreshActiveProvider(")
        assertTrue(
            "refreshActiveProvider 必须用 getEffectiveChatAiConfig()（含分组）；" +
                "用 getAiConfig() 会让分组会话里的图标画成全局那家",
            body.contains("getEffectiveChatAiConfig("),
        )
        assertFalse(
            "refreshActiveProvider 不允许退回 getAiConfig()（那是绕过分组的全局档）",
            body.contains("getAiConfig()"),
        )
    }

    /**
     * 驱动的时机（这一半是第二次 bug 的真因）：
     * 计算本身的键里必须有 currentSessionId。
     */
    @Test
    fun `图标刷新必须挂在当前会话变化上`() {
        val src = read(CHAT_SCREEN)
        val blocks = driveBlocks(src)
        assertTrue(
            "找不到任何 LaunchedEffect 驱动 refreshActiveProvider()；" +
                "图标将不会随会话变化重算",
            blocks.isNotEmpty(),
        )
        assertTrue(
            "refreshActiveProvider() 的 LaunchedEffect 键里必须含 ChatStateHolder.currentSessionId，" +
                "否则进入某分组的会话后图标仍是上一次（全局那家）的结果。实际键：" +
                blocks.joinToString(" | ") { it.ifBlank { "<空>" } },
            blocks.any { it.contains("currentSessionId") },
        )
    }

    /** 第二次 bug 的原样形态：只在首帧算一次。 */
    @Test
    fun `不允许只靠 Unit 键计算一次图标`() {
        val src = read(CHAT_SCREEN)
        val stale = "LaunchedEffect(Unit){refreshActiveProvider()}"
        assertFalse(
            "发现 `LaunchedEffect(Unit) { refreshActiveProvider() }` —— " +
                "这会让图标只在首帧算一次，切会话/进分组都不刷新（2026-12-13 用户实测 bug）",
            src.filterNot { it.isWhitespace() }.contains(stale),
        )
        assertEquals(
            "同一原因：不允许出现以 Unit 为键的图标计算",
            0,
            driveBlocks(src).count { it.trim() == "Unit" },
        )
    }

    /** 抓所有「LaunchedEffect(键...) { refreshActiveProvider() }」并返回键文本。 */
    private fun driveBlocks(src: String): List<String> =
        Regex("""LaunchedEffect\(([\s\S]{0,600}?)\)\s*\{\s*refreshActiveProvider\(\)""")
            .findAll(src)
            .map { it.groupValues[1] }
            .toList()

    private fun read(rel: String): String = File(findSourceSet(), rel).readText(Charsets.UTF_8)

    /** 取一个函数的函数体（到下一个同缩进的 `}` 为止，够用且不依赖解析器）。 */
    private fun fnBody(src: String, declMark: String): String {
        val start = src.indexOf(declMark)
        assertTrue("找不到函数声明 [$declMark]", start >= 0)
        val end = src.indexOf("\n    }", start)
        assertTrue("找不到函数体结束符 [$declMark]", end > start)
        return src.substring(start, end)
    }

    /** 与 DshPetModelSourceContractTest / AiMainLoopContractTest 同一套向上定位策略。 */
    private fun findSourceSet(): File {
        val anchor = "java/com/rokidlab/phone/store/ChatGroupStore.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, anchor).isFile) return dir
            if (File(dir, "phone-app/src/main/$anchor").isFile) return File(dir, "phone-app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate $anchor from ${System.getProperty("user.dir") ?: "."}")
    }
}
