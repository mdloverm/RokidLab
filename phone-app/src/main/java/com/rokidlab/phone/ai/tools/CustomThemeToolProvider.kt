package com.rokidlab.phone.ai.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.dsh.CustomThemeBuilder
import com.rokidlab.phone.ai.dsh.ImagePaletteExtractor
import com.rokidlab.phone.ai.dsh.ThemePalettePayload
import com.rokidlab.phone.ai.dsh.ThemeProfile
import com.rokidlab.phone.ai.dsh.ThemeStore
import com.rokidlab.phone.ai.dsh.Wallpaper
import com.rokidlab.phone.ai.dsh.WallpaperStore
import com.rokidlab.phone.design.theme.BrewThemeManager
import org.json.JSONObject
import java.io.File

/**
 * 对话自制主题工具（2026-11-27）：用户在对话里说「用这张图/这几个颜色做个主题」，
 * AI 调 [TOOL_MAKE_THEME] 生成 Lab 17 槽位色板、落盘并激活。
 *
 * 输入二选一（都有则 image 优先）：
 * - `image`：用户在对话里发过的图的 `file://` 路径（该轮用户消息自带，见 ChatScreen.sendWithAttachments）；
 * - `colors`：空格/逗号分隔的 `#RRGGBB` 种子色，第一个为主色。
 *
 * 🚨 与 [com.rokidlab.phone.ai.dsh.CssThemeParser] 的导入主题走**同一套 17 槽位色板契约**
 * （[CustomThemeBuilder] 复用 mapTheme），不是第二套配色规则。
 *
 * 🚨 眼镜配色只经 [ThemeStore.activateBundle] 里的 [com.rokidlab.phone.ai.dsh.ThemePalettePush]
 * 预留接口（今天无 sink = no-op）。工具返回文本必须如实说明「彩色眼镜推送未接通」，
 * 不得让模型向用户宣称眼镜端已变色——这是 A1 核验层要守的同一条等号。
 */
internal object CustomThemeToolProvider : ToolProvider {

    const val TOOL_MAKE_THEME = "make_theme"

    override val toolNames = setOf(TOOL_MAKE_THEME)

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = TOOL_MAKE_THEME,
            group = ToolRegistry.DOMAIN_DISPLAY,
            displayNameRes = R.string.ai_tool_make_theme_name,
            descriptionRes = R.string.ai_tool_make_theme_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            statusText = "正在生成主题配色…",
            // 单槽位全局配色（新主题顶掉旧配色）+ 写盘 ⇒ 必须串行，失败不重试
            sideEffect = true,
            schema = toolSchema(
                name = TOOL_MAKE_THEME,
                description = "根据一张图片或几个颜色，为 Lab 手机端制作并应用一套全局主题配色。" +
                    "用户说「用这张图做主题/按这个配色换主题」时调用：图片传用户消息里附带的 file:// 路径" +
                    "（用户在对话里发过图时，该轮用户消息会带一个本地路径，直接传它，手机端自己读文件取色）；" +
                    "或直接传 colors（空格分隔的 #RRGGBB，第一个是主色）。两者都给时以 image 为准。" +
                    "用户说「这张图当壁纸/设为聊天背景」时传 wallpaper=true：这张图会复制成主题附带的隐藏壁纸，" +
                    "随主题一起生效、一起删除；不传则只取色不改背景。" +
                    "可选 name 指定主题名。生成 17 槽位色板、保存并立即生效；" +
                    "⚠️ 彩色眼镜配色推送尚未接通，只能说手机端已换色，不要说眼镜也变了。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "image" to mapOf(
                            "type" to "string",
                            "description" to "可选。图片地址：用户在对话里发过的图的 file:// 本地路径（首选），或绝对路径；手机端自己读文件取色",
                        ),
                        "colors" to mapOf(
                            "type" to "string",
                            "description" to "可选。空格或逗号分隔的 #RRGGBB 种子色，如 '#7C3AED #00D2D3'；第一个是主色",
                        ),
                        "name" to mapOf(
                            "type" to "string",
                            "description" to "可选。主题名称，不填则自动命名为「取自图片」/「配色主题」",
                        ),
                        "wallpaper" to mapOf(
                            "type" to "boolean",
                            "description" to "可选，默认 false。用户明确说图片当壁纸/设为聊天背景时传 true；" +
                                "仅给 colors（没有图片）时无效。原图会复制进 App 私有目录作主题附带壁纸随主题切换/删除",
                        ),
                    ),
                    // 不写 required：image 与 colors 二选一，由 execute 校验
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        if (name != TOOL_MAKE_THEME) throw IllegalArgumentException("未知工具: $name")
        return makeTheme(context, args)
    }

    /**
     * 纯逻辑：参数归一化（image / colors → CustomThemeBuilder.Seeds），可单测。
     * 图片解码不在这里——[execute] 先把图片取色成种子色再调本函数。
     */
    internal fun normalizeSeeds(
        imageAccents: List<String>,
        colorsArg: String,
    ): CustomThemeBuilder.Seeds {
        val fromColors = colorsArg.split(Regex("[\\s,，、]+"))
            .map { it.trim() }.filter { it.isNotEmpty() }
        val accents = if (imageAccents.isNotEmpty()) imageAccents else fromColors
        return CustomThemeBuilder.Seeds(accents = accents)
    }

    /**
     * 主题附带的隐藏壁纸档案（纯函数可测）：id 从主题 id 派生，source 用**主题 id**
     * 而不是 "custom:image" 这种公共标签——[ThemeStore.removeBundle] 按 source 整组清理，
     * 公共标签会让「删主题 A」把「主题 B 的壁纸」一起删掉。
     */
    internal fun wallpaperMetaFor(themeId: String, themeName: String): Wallpaper = Wallpaper(
        id = "dsh-wall-$themeId",
        name = "「$themeName」壁纸",
        source = themeId,
        imagePath = "", // saveImported 会覆盖成落盘后的真实路径
        importedAt = System.currentTimeMillis(),
        hidden = true, // 主题附带资产，不进壁纸列表；随主题激活/删除
    )

    private fun makeTheme(context: Context, args: JSONObject): String {
        val imageArg = args.optString("image").trim()
        val colorsArg = args.optString("colors").trim()
        val nameArg = args.optString("name").trim()
        val wantWallpaper = args.optBoolean("wallpaper", false)

        val themeId = "custom-" + System.currentTimeMillis().toString(16) + "-" +
            (0..0xFFFF).random().toString(16)
        val imagePath = imageArg.removePrefix("file://")
        val fromImage = imageArg.isNotEmpty()

        val imageAccents: List<String>
        if (fromImage) {
            val bitmap = decodeLocalBitmap(imagePath)
                ?: return "主题生成失败：图片读取失败（$imagePath）。确认是用户刚发的图、路径存在且为 JPEG/PNG。"
            imageAccents = ImagePaletteExtractor.extract(bitmap, limit = 8).accents
            if (imageAccents.isEmpty()) {
                return "主题生成失败：这张图取不到可用颜色（可能整张近乎纯白/纯黑）。" +
                    "请直接传 colors 参数指定几个 #RRGGBB。"
            }
        } else {
            imageAccents = emptyList()
        }

        val seeds = normalizeSeeds(imageAccents, colorsArg)
        val built = CustomThemeBuilder.build(seeds)
            ?: return "主题生成失败：没有可用的颜色种子。请传 colors（如 '#7C3AED #00D2D3'）" +
                "或让用户发一张有颜色的图。"

        val themeName = nameArg.ifBlank { if (fromImage) "取自图片" else "配色主题" }
        // 每个自制主题独立成组：source 带 id，避免 removeBundle 的「同源整组」规则误伤别的主题
        val source = if (fromImage) "custom:image:$themeId" else "custom:colors:$themeId"
        var profile = ThemeProfile(
            id = themeId,
            name = themeName,
            source = source,
            colors = built.slots,
            importedAt = System.currentTimeMillis(),
        )

        // 图片当壁纸：复制原图字节进 App 私有目录，登记为 hidden 资产随主题激活/删除。
        // 壁纸失败只降级（配色照常生效），但返回文本必须如实说明背景没换。
        var wallpaperNote = ""
        if (wantWallpaper && fromImage) {
            val bytes = runCatching { File(imagePath).readBytes() }.getOrNull()
            wallpaperNote = if (bytes == null) {
                "图片设为壁纸失败：源文件读不到（$imagePath）；配色已生效，聊天背景未改变。"
            } else {
                when (val saved = WallpaperStore.saveImported(context, wallpaperMetaFor(themeId, themeName), bytes)) {
                    is WallpaperStore.ImportResult.Ok -> {
                        profile = profile.copy(wallpaperId = saved.wallpaper.id)
                        "聊天背景已设为这张图（壁纸 id=${saved.wallpaper.id}，随主题切换/删除）。"
                    }
                    is WallpaperStore.ImportResult.Fail ->
                        "图片设为壁纸失败：${saved.reason}；配色已生效，聊天背景未改变。"
                }
            }
        }

        val saved = runCatching {
            ThemeStore.saveImported(context, profile)
            // 唯一激活入口：内置换色 + 壁纸 + 眼镜配色预留推送都在这里
            ThemeStore.activateBundle(context, profile)
        }.onFailure {
            // 主题落盘/激活失败时把刚复制的壁纸也清掉，不留孤儿资产
            profile.wallpaperId?.let { id -> runCatching { WallpaperStore.remove(context, id) } }
        }.isSuccess
        if (!saved) {
            return "主题生成失败：色板已算出但落盘/激活失败，手机端配色与背景均未改变。"
        }

        val active = BrewThemeManager.activeCustomId == profile.id
        if (!active) {
            return "主题生成异常：主题「$themeName」已落盘，但当前激活主题未指向它（active=${BrewThemeManager.activeCustomId}）。" +
                "不要向用户宣称已换色；可让用户到美化页手动选择。"
        }

        val preview = listOf("bg", "panel", "chat", "store", "projection", "textBright")
            .joinToString("、") { "$it=${built.slots[it]}" }
        return buildString {
            append("主题「$themeName」已生成并应用到手机端（id=${profile.id}）。")
            append("色板：$preview。")
            append("来源：$source，种子色：${seeds.accents.joinToString(" ")}，主色 ${built.primary}。")
            append("可在侧栏「美化 → 主题」里切换或删除。")
            append(wallpaperNote)
            append("⚠️ 彩色眼镜配色推送尚未接通（当前无 sink），眼镜端不会变色；")
            append("主题配色已按可序列化 payload 预留（schema=${ThemePalettePayload.SCHEMA_V1}），后续彩色眼镜上线可直接推送。")
        }
    }

    /** 本地图片安全解码：先量尺寸，>32MB 拒绝，inSampleSize 压到长边 ≤2048 防 OOM。 */
    private fun decodeLocalBitmap(path: String): Bitmap? {
        if (path.isBlank()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth.toLong() * bounds.outHeight > 32L * 1024 * 1024) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2048) sample *= 2
        return BitmapFactory.decodeFile(
            path, BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }
}
