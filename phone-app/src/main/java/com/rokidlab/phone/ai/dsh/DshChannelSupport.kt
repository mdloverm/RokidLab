package com.rokidlab.phone.ai.dsh

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.ViewSidebar
import androidx.compose.ui.graphics.vector.ImageVector
import com.rokidlab.phone.R

/**
 * Lab 七条安装通道的展示映射（2026-12-18 插件中心分类改版）。
 *
 * ## 为什么用它替代 dsh 官方的 16 类
 * 官方 16 类（knowledge/office/appearance/files/web/…）是 dsh **聚合站的功能维度**，
 * 回答的是「这插件属于哪类业务」；而用户真正要回答的是「**这东西能装到 Lab 的哪儿**」。
 * 官方 16 类的实测分布（16687 条）里 90% 落在与 Lab 通道毫无关系的类目
 * （knowledge 2375 / office 1733 / files 1686…），对「我能不能装、装成什么」零信息量。
 *
 * ## 数据是真的吗？——是的，且比官方分类更准
 * 通道归属的判据是插件自己 `package.json` 里的**作者声明字段**
 * （`dsh.client.inject` / `dsh.bundle.patch` / `exports['./client']` / `keywords` / `bin`），
 * 由 [PluginClassifier.fromFacts] 读出，不是按名字猜。实测对比（npm 源 500 样本）：
 * - 只看索引元数据（[PluginClassifier.fromIndex]）→ 可装率 **8.3%**
 * - 读真实清单（[PluginClassifier.fromFacts]）→ 可装率 **42.8%**
 * 侧栏/宿主半这类**结构性**依赖（`inject` 里点名 sidebar 模块）在清单里是硬证据。
 *
 * 数据口径（2026-12-18 更新）：
 * - npm 源（42%）走 registry /latest；git 源（58%）走 **jsDelivr 镜像**
 *   （`cdn.jsdelivr.net/gh/{repo}@{commit}/package.json`，实测 11/12 可达且带 `dsh` 字段）。
 *   两条路都能拿到真清单，不再有「git 源拿不到」的硬缺口。
 * - 但补全是**渐进**的（1.6 万条后台跑），且少量 git 仓库本身 404 ⇒ 补全完成前
 *   通道计数是「当前已知」下限，UI 用 `~` 标出。数字随补全增长是实情，不是 bug。
 *
 * 纯 JVM 可测（[ImageVector] 是纯 Kotlin 对象；R 常量在 unit test classpath 可用）。
 */
internal object DshChannelSupport {

    /**
     * 七条通道的**固定语义顺序**（与 [PluginClassifier.Target] 一一对应）。
     *
     * 顺序按 Lab 用户的认知排：外观类（壁纸/主题/桌宠）→ 功能类（侧栏）→ 能力类（技能/MCP/宿主）。
     * 刻意**不按条数降序**——条数会随清单补全一路增长，动态排序会让 chip 位置不断搬家，
     * 用户点着点着目标就跑了。固定顺序 = 稳定的位置。
     */
    val ORDER: List<PluginClassifier.Target> = listOf(
        PluginClassifier.Target.WALLPAPER,
        PluginClassifier.Target.THEME,
        PluginClassifier.Target.PET_SKIN,
        PluginClassifier.Target.SIDEBAR,
        PluginClassifier.Target.SKILL,
        PluginClassifier.Target.MCP,
        PluginClassifier.Target.HOST,
    )

    /** 通道 → 矢量图标。 */
    private val ICONS: Map<PluginClassifier.Target, ImageVector> = mapOf(
        PluginClassifier.Target.WALLPAPER to Icons.Filled.Image,
        PluginClassifier.Target.THEME to Icons.Filled.Palette,
        PluginClassifier.Target.PET_SKIN to Icons.Filled.SmartToy,
        PluginClassifier.Target.SIDEBAR to Icons.Filled.ViewSidebar,
        PluginClassifier.Target.SKILL to Icons.Filled.MenuBook,
        PluginClassifier.Target.MCP to Icons.Filled.Extension,
        PluginClassifier.Target.HOST to Icons.Filled.Code,
    )

    /** 通道 → 本地化名资源。复用既有的 plugin_type_* 文案（卡片类型签同款，避免两套叫法）。 */
    private val LABELS: Map<PluginClassifier.Target, Int> = mapOf(
        PluginClassifier.Target.WALLPAPER to R.string.plugin_type_wallpaper,
        PluginClassifier.Target.THEME to R.string.plugin_type_theme,
        PluginClassifier.Target.PET_SKIN to R.string.plugin_type_pet,
        PluginClassifier.Target.SIDEBAR to R.string.plugin_type_sidebar,
        PluginClassifier.Target.SKILL to R.string.plugin_type_skill,
        PluginClassifier.Target.MCP to R.string.plugin_type_mcp,
        PluginClassifier.Target.HOST to R.string.plugin_type_host,
    )

    /** 通道图标；未知/非七通道返回 null（调用方回退标题首字符）。 */
    fun icon(target: PluginClassifier.Target?): ImageVector? = target?.let { ICONS[it] }

    /** 通道名资源；未知/非七通道返回 null。 */
    fun labelRes(target: PluginClassifier.Target?): Int? = target?.let { LABELS[it] }

    /** 是否是七条通道之一。 */
    fun isChannel(target: PluginClassifier.Target): Boolean = ICONS.containsKey(target)
}
