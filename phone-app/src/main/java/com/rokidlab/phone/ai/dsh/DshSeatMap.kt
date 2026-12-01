package com.rokidlab.phone.ai.dsh

/**
 * Lab 的「Compose seat」契约（2026-11-24，阶段 B 第二批：动态 slot 桥）。
 *
 * 官方契约（deepseek-harness @ 4b399c39 源码精读，非插件反推）：
 * - `packages/client/ui-layout/src/client/index.ts` 的 SlotMap：`shell.overlay` 是
 *   **list 型** additive seat（条目互不遮挡、层本身 click-through、条目自行 opt-in
 *   指针事件）；`shell.bottom` / `shell.leading` 是 single 型。Lab 的全屏透明覆盖层
 *   （DshPetOverlay，overlay 模式渲染全部非 sidebar/main 槽）就是 shell.overlay 的
 *   原生等价物——本枚举把它正式收编为 [DshSeat.SHELL_OVERLAY]。
 * - `packages/client/ui-conversation/src/client/contract/slots.ts`：会话顶栏 utilities
 *   ＝ `conversation.session.header.utilities`（single）；输入区 dock 族＝
 *   `conversation.input.dock` / `conversation.input.overlay` / `conversation.input.left`
 *   （均 list 型，session scope）。
 * - 品牌位＝ `sidebar.brand.name` / `sidebar.brand.mark`（sidebar 包）与
 *   `conversation.hero.brand.mark`（空对话 hero 区）。
 * - 设置节容器＝ `settings.section`（节）与 `settings.general.item`（通用页条目）——
 *   Lab 里这两类槽已由面板 WebView 的「设置卡片槽」分支渲染（host.js App cards），
 *   收编进 [DshSeat.SETTINGS] 只为占位判定统一，不新增渲染面。
 *
 * 职责边界：本文件只做「官方槽名 → Lab seat」的**唯一映射表**，正反两个方向都用它
 * （占位判定按 seat 查槽名集、槽名归座按 [seatOf]）。host.js 的 seat 过滤是 JS 侧
 * 的精确名匹配（不引本表——JS 里只拿单个槽名），两边语义一致性由冒烟测试盯。
 */
enum class DshSeat(
    /** 该 seat 承接的官方槽名全集（精确匹配，无前缀通配）。 */
    val slotNames: Set<String>,
) {
    /** 品牌位：侧栏品牌名/标 + 空对话 hero 区的品牌标。 */
    BRAND(
        setOf(
            "sidebar.brand.name",
            "sidebar.brand.mark",
            "conversation.hero.brand.mark",
        ),
    ),

    /** 会话顶栏工具位：`conversation.session.header.utilities`（官方 single 型）。 */
    HEADER_UTILITIES(setOf("conversation.session.header.utilities")),

    /** 输入区 dock 族：dock（主）/ overlay（输入框上浮层）/ left（输入框左侧工具列）。 */
    INPUT_DOCK(
        setOf(
            "conversation.input.dock",
            "conversation.input.overlay",
            "conversation.input.left",
        ),
    ),

    /**
     * 全屏浮层：官方 list 型 + click-through。Lab 的 DshPetOverlay（overlay 模式）
     * 就是它的宿主——占位信息由 overlay 表面的槽位上报提供，本 seat 不新建 WebView。
     */
    SHELL_OVERLAY(setOf("shell.overlay")),

    /** 设置节容器：settings.section / settings.general.item（面板 WebView 已渲染）。 */
    SETTINGS(setOf("settings.section", "settings.general.item")),

    /**
     * 会话体内一轮回答的**尾部特性位**（`conversation.chat.turnTail`，官方 **list** 型，
     * owner props = `{turn, seq, openFile}`，语义：一轮完成后、标准动作行之前的特性条目）。
     *
     * ⚠️ Lab 限额：官方每轮都渲染，Lab 只给**最新一轮完成的 AI 消息**挂（WebView 是重量单位，
     * 30 轮对话挂 30 个必然 OOM）。见 `ChatTurnTailSeat` KDoc。
     */
    TURN_TAIL(setOf("conversation.chat.turnTail")),

    /**
     * 会话体内**代码块接管位**（`conversation.chat.markdown.fence`，官方 **hoc** 型，
     * owner = `MarkdownDelegateFenceInfo`，语义：围绕一个 Markdown 代码块的层，内容是纯 code block）。
     *
     * ⚠️ Lab 限额：插件必须在 def 里声明要接管的**语言**（`language`/`languages`），
     * 且单条消息最多接管**一个**代码块；未声明语言 = 不接管（fail-closed，见 `DshSeatMeta`）。
     */
    MARKDOWN_FENCE(setOf("conversation.chat.markdown.fence")),
    ;

    companion object {
        /** 槽名 → seat（精确匹配）。未知槽名返回 null——不猜前缀，未知就是未知。 */
        fun seatOf(slotName: String): DshSeat? =
            entries.firstOrNull { slotName in it.slotNames }
    }
}
