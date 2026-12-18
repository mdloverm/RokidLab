package com.rokidlab.phone.ai

import com.rokidlab.phone.R

/**
 * 分组**工具预设**（2026-12-16，对标 DSH `agentPresets` 的 Lab 版）。
 *
 * ## 是什么
 * 分组的能力收窄本来就是一张**排除表**（见 [GroupToolScope]），但用户要建一个
 * 「查资料」分组时得在 100+ 个工具里逐个勾掉不想要的 —— 门槛高到几乎没人用。
 * 这里给出几套**预置的排除集合**，一键套用，之后仍可继续手工微调。
 *
 * ## 三条设计约束
 * 1. **只产出排除表，不产出启用表** —— 与分组的「只收窄不放宽」同一条纪律：
 *    预设算出来的是「该停用谁」，有效能力恒等于「全局已开启 ∩ 未排除」，
 *    所以预设**不可能**把用户全局关掉的能力偷偷打开。
 * 2. **规则是纯函数（类别 + 风险档 → 留不留）**，不是手抄工具名清单：
 *    新增工具只要写了 `category`/`risk`（`ToolEntry` 的必填项）就自动归位，
 *    不会出现「名单漏了一个新工具 ⇒ 预设以为它不存在 ⇒ 它一直开着」的死角。
 *    也正因如此本对象不依赖 Android（[ToolRegistry.toolList] 在 JVM 单测里可直读）。
 * 3. **作用域与分组编辑对话框的清单完全一致**（[factsOf] 的过滤条件）：
 *    `!hidden && category != MCP` —— 只动用户**看得见、勾得到**的那些工具。
 *    hidden（内部机制，如读日志/放弃任务记账）不该被预设静默砍掉；
 *    MCP 走 **server 粒度**收窄（[com.rokidlab.phone.store.ChatGroupMeta.disabledMcpServers]），
 *    按 wire name 排除既看不见也留不住（server 重连后名字才存在）。
 *
 * ## 套用语义（给 UI 的口径）
 * 套用某预设 = `disabledTools = excludedFor(preset)`（**整体替换**当前工具勾选），
 * 不碰 MCP / 技能 / 人设 / 模型。替换而不是叠加：预设是「这个 agent 能碰什么」的
 * 一套完整答案，叠加会让上一套预设的残留变成看不见的暗坑。
 */
object GroupToolPresets {

    /**
     * 预设计算用的工具事实（只取规则需要的三个字段）。
     *
     * 刻意不复用 [ToolRegistry.ToolMeta]：那是个带资源 ID 与动态名的 UI 视图对象，
     * 而预设只需要「叫什么、属于哪类、多危险」。这也让单测能直接喂假数据。
     */
    data class ToolFact(
        val name: String,
        val category: ToolRegistry.ToolCategory,
        val risk: ToolRisk,
    )

    /**
     * 一套预置收窄。`id` 稳定（不进盘，但单测与日志引用它）；文案走 `strings.xml` 双语。
     *
     * 顺序 = UI 上 chip 的展示顺序：从「最收」到「最放」（纯聊天 → 只读 → 查资料 →
     * 文件写作 → 控设备 → 开发者），用户从左往右看就能找到自己想要的松紧度。
     */
    enum class Preset(
        val id: String,
        val nameRes: Int,
        val descRes: Int,
    ) {
        /** 零工具：纯聊天（陪伴 / 角色扮演），连查询都不给 */
        CHAT(
            id = "chat",
            nameRes = R.string.chat_groups_preset_chat,
            descRes = R.string.chat_groups_preset_chat_desc,
        ) {
            override fun keeps(category: ToolRegistry.ToolCategory, risk: ToolRisk): Boolean = false
        },

        /** 只留只读档（风险分级直接复用 [ToolRisk]：READ_ONLY = 无副作用） */
        READ_ONLY_ADVISOR(
            id = "readonly",
            nameRes = R.string.chat_groups_preset_readonly,
            descRes = R.string.chat_groups_preset_readonly_desc,
        ) {
            override fun keeps(category: ToolRegistry.ToolCategory, risk: ToolRisk): Boolean =
                risk == ToolRisk.READ_ONLY
        },

        /** 查资料：只读 + 只要「信息与联网 / 文件」两类（排除设备状态类只读，如读剪贴板/通知） */
        RESEARCH(
            id = "research",
            nameRes = R.string.chat_groups_preset_research,
            descRes = R.string.chat_groups_preset_research_desc,
        ) {
            override fun keeps(category: ToolRegistry.ToolCategory, risk: ToolRisk): Boolean =
                risk == ToolRisk.READ_ONLY &&
                    category in setOf(
                        ToolRegistry.ToolCategory.INFO_WEB,
                        ToolRegistry.ToolCategory.FILES,
                    )
        },

        /** 文件与写作：信息与联网 + 文件两类，但排掉不可撤销的外部副作用（删文件 / 删知识库） */
        FILES_WRITING(
            id = "writing",
            nameRes = R.string.chat_groups_preset_writing,
            descRes = R.string.chat_groups_preset_writing_desc,
        ) {
            override fun keeps(category: ToolRegistry.ToolCategory, risk: ToolRisk): Boolean =
                category in setOf(
                    ToolRegistry.ToolCategory.INFO_WEB,
                    ToolRegistry.ToolCategory.FILES,
                ) && risk != ToolRisk.EXTERNAL_SIDE_EFFECT
        },

        /** 控设备：手机/眼镜/媒体/定时/目标五类全开 + 所有只读查询（外部副作用仍走确认闸门） */
        DEVICE(
            id = "device",
            nameRes = R.string.chat_groups_preset_device,
            descRes = R.string.chat_groups_preset_device_desc,
        ) {
            override fun keeps(category: ToolRegistry.ToolCategory, risk: ToolRisk): Boolean =
                risk == ToolRisk.READ_ONLY ||
                    category in setOf(
                        ToolRegistry.ToolCategory.PHONE,
                        ToolRegistry.ToolCategory.GLASSES,
                        ToolRegistry.ToolCategory.MEDIA,
                        ToolRegistry.ToolCategory.TIMER,
                        ToolRegistry.ToolCategory.GOAL,
                    )
        },

        /** 开发者：文件/本机执行/信息联网/AIUI 页面/网页/屏幕，排除手机与眼镜控制 */
        DEVELOPER(
            id = "developer",
            nameRes = R.string.chat_groups_preset_developer,
            descRes = R.string.chat_groups_preset_developer_desc,
        ) {
            override fun keeps(category: ToolRegistry.ToolCategory, risk: ToolRisk): Boolean =
                category in setOf(
                    ToolRegistry.ToolCategory.FILES,
                    ToolRegistry.ToolCategory.SHELL,
                    ToolRegistry.ToolCategory.INFO_WEB,
                    ToolRegistry.ToolCategory.AIUI,
                    ToolRegistry.ToolCategory.SCREEN,
                    ToolRegistry.ToolCategory.BROWSER,
                )
        },
        ;

        /**
         * 该预设**保留**这个工具吗？（true = 留给这个分组；false = 进排除表）
         *
         * 判据只有「用户视角类别 + 风险档」两项 —— 都是工具自己的声明字段，
         * 所以新工具一登记就自动按预设归类，不需要回来改本文件。
         */
        abstract fun keeps(category: ToolRegistry.ToolCategory, risk: ToolRisk): Boolean
    }

    /**
     * 把一份工具清单筛成预设可用的「事实表」——**过滤条件就是分组编辑对话框的清单口径**。
     *
     * @param riskOf 由调用方注入（生产传 `ToolRegistry::riskOfOrNull`；单测传假 lambda）：
     *   本对象不直接抓 [ToolRegistry]，所以纯 JVM 单测能完全脱离 Android 运行时。
     * @return 过滤掉 hidden 与 MCP/DSH 宿主插件动态工具、且**查得到风险档**的工具；顺序与入参一致（稳定输出）。
     *
     * 查不到风险档的（只可能是伪工具 / 已下线的历史名）直接跳过：跳过 = 既不留也不排除
     * （不会污染排除表，也不会被当成可留），与 `ToolRiskMap.riskOf` 的「未知即最保守」
     * 不冲突 —— 预设不做安全判定，安全判定始终是审批闸门。
     */
    fun factsOf(
        metas: List<ToolRegistry.ToolMeta>,
        riskOf: (String) -> ToolRisk?,
    ): List<ToolFact> = metas
        .asSequence()
        // 与 ChatSessionsDialog 的 toolMetas 同口径：动态外部工具（MCP / DSH 宿主插件）不逐项进分组清单
        // —— 它们的工具名随 server/插件启停变化，且默认全关，由全局开关统一管理
        .filter {
            !it.hidden &&
                it.category != ToolRegistry.ToolCategory.MCP &&
                it.category != ToolRegistry.ToolCategory.DSH
        }
        .mapNotNull { m -> riskOf(m.name)?.let { r -> ToolFact(m.name, m.category, r) } }
        .toList()

    /**
     * 生产环境的工具事实表（直读 [ToolRegistry]）。
     *
     * ⚠️ 每次调用都会遍历一次全量工具表 —— UI 侧应在 `remember` 里取一次复用，
     * 不要在每个 chip 的点击回调里现算。
     */
    fun facts(): List<ToolFact> =
        factsOf(ToolRegistry.toolList) { name -> ToolRegistry.riskOfOrNull(name) }

    /**
     * 某预设的**排除集合**（写进 `ChatGroupMeta.disabledTools` 的那个集合）。
     *
     * 返回值恒为 [facts] 的子集，且只含「该预设不要的」；`CHAT` 会给全量
     * （即「什么工具都不给」），这是唯一一个保留集为空的预设。
     */
    fun excludedFor(preset: Preset, facts: List<ToolFact>): Set<String> =
        facts.asSequence()
            .filterNot { preset.keeps(it.category, it.risk) }
            .mapTo(LinkedHashSet()) { it.name }

    /**
     * 当前排除表**正好等于**哪个预设？（没有 = null，表示自定义或未收窄）
     *
     * 用于 UI 的 chip 选中态：勾选态完全由 `disabledTools` 推导，不额外存一份
     * 「上次点了哪个预设」的界面状态 —— 否则用户手工改了勾选、chip 还亮着，
     * 界面说的和实际生效的就不是一回事（分组收窄最忌讳这种分裂）。
     *
     * 手工微调后不匹配任何预设是**正常**的（返回 null，所有 chip 都不亮）。
     */
    fun matched(disabledTools: Set<String>, facts: List<ToolFact>): Preset? =
        if (disabledTools.isEmpty()) {
            null
        } else {
            Preset.entries.firstOrNull { excludedFor(it, facts) == disabledTools }
        }

    /**
     * 套用某预设后的新排除表（纯函数，方便 UI 直接赋值 + 单测断言）。
     *
     * 等价于 `excludedFor(preset, facts)`；单独给出是为了让「套用」这个动作在
     * 调用侧只出现一次、语义显式（**整体替换**，不是 `+` 累加）。
     */
    fun apply(preset: Preset, facts: List<ToolFact>): Set<String> = excludedFor(preset, facts)
}
