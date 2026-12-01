package com.rokidlab.phone.ai.dsh

/**
 * 插件 WebView 沙箱策略（阶段 C 第 3 项 + 阶段 D 运行时拦截，2026-11-24）。
 *
 * ## 改造前的问题
 * 三处宿主（DshPluginPanel / DshPetOverlay / DshSeatHost）各自写了一份 WebView 配置，
 * 且都是**最宽**的那一档：
 * - `allowUniversalAccessFromFileURLs = true` —— 任何插件都能从 file:// 页面向任意域名发
 *   XHR/fetch（绕过同源）。这是用户为 dsh-desktop-pet 的 Petdex 通道明确豁免过的，
 *   但**不该是默认值**：一个纯 UI 插件没有理由拿到出站能力。
 * - `setWebContentsDebuggingEnabled(true)` —— **无条件**开，正式包里也开，等于任何接了
 *   USB 的人都能 attach DevTools 读插件内存（含设置里的 token）。
 * - 没有显式关 `allowContentAccess` / `allowFileAccessFromFileURLs`。
 *
 * ## 本对象的三条判据
 * 1. **Debug 才开调试**（[debuggable]）—— 正式包一律关，没有"装机调试期"例外；
 * 2. **出站由能力声明驱动**（[networkEgress]）—— 只有 package.json 声明了
 *    `dsh.capabilities: ["network:egress"]` 的插件才放开 universal access；
 *    未声明的按最保守处理（PluginClassifier 的 fail-closed 同源）；
 * 3. **file:// 互相不可读**（[fileAccessFromFileUrls] 恒 false）—— 插件用自己的
 *    client.js 工作，不需要读别的 file:// 资源；宿主页在 assets 里，assets 不受此限。
 *
 * ## 为什么不做成"拦截器"
 * 这些是 WebView 的**创建期开关**，不是运行时可改的策略（Android 上改 settings 只影响
 * 后续请求，且已发起的请求不受控）。所以正确做法是"创建时按声明定档"，
 * 而不是运行时再判——沙箱边界应该在**能力到达之前**就存在（结构隔离 > 运行时拒绝）。
 */
object DshSandbox {

    /**
     * 一个插件 WebView 的完整策略。**默认值 = 最保守档**：
     * 无出站、无调试、无 file 互读——不符声明的插件不会因为漏判而拿到能力。
     */
    data class Policy(
        /** 出站 HTTP(S) 是否放行（`allowUniversalAccessFromFileURLs`）。 */
        val networkEgress: Boolean = false,
        /** WebView DevTools 是否可 attach（仅 Debug 构建）。 */
        val debuggable: Boolean = false,
        /**
         * `allowFileAccess`：宿主页在 `file:///android_asset/`，必须为 true 才能加载。
         * 这是**能力最小集**，不可关。
         */
        val fileAccess: Boolean = true,
    )

    /** 放行出站的能力名（官方标识，见 [DshCapabilities]）。 */
    const val CAP_NETWORK = "network:egress"

    /**
     * 按插件的声明能力推导策略。
     *
     * @param capabilities 插件 `dsh.capabilities`（[SidePanelSection.capabilities]）
     * @param debuggable 当前构建是否 Debug（调用方传 `BuildConfig.DEBUG`）
     */
    fun policyFor(capabilities: List<String>, debuggable: Boolean): Policy = Policy(
        networkEgress = capabilities.any { it.trim() == CAP_NETWORK },
        debuggable = debuggable,
        fileAccess = true,
    )

    /**
     * 宠物覆盖层的策略：覆盖层跑的是**桌宠插件**，它的取数通道（Petdex / 皮肤素材）
     * 一直是靠出站实现的，且用户已明确豁免。这里不做能力判定——但**调试仍只 Debug 开**。
     *
     * ⚠️ 如实说明（第十五批 2026-11-25 更新）：皮肤 JS 的 `dsh.capabilities` 现在**可得**
     * （DshPetSkinImporter 抄进 PetSkin.meta），覆盖层的**工具桥**已按能力授权
     * （DshPetOverlayState.activeCaps）。但**网络出站豁免保持不变**：历史已导入的皮肤
     * meta 里没有声明（空表），收口出站会让它们集体断网——这是行为变更，属产品决定，
     * 不在本批做。即：工具面已按能力收口，`file://` 出站面仍是已知不对称。
     */
    fun overlayPolicy(debuggable: Boolean): Policy = Policy(
        networkEgress = true,
        debuggable = debuggable,
        fileAccess = true,
    )

    /**
     * seat 表面策略：seat 挂的是"已经跑起来的同一个插件"，能力应与它一致。
     * [capabilities] 由调用方从 [SidePanelSection] 或 [PetSkin] 侧取；取不到 = 空表 = 保守。
     */
    fun seatPolicy(capabilities: List<String>, debuggable: Boolean): Policy =
        policyFor(capabilities, debuggable)
}
