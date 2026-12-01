package com.rokidlab.phone.design.theme

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.dsh.DshThemeTokens
import org.json.JSONObject

/**
 * 主题枚举（名称和描述通过 string 资源支持多语言）
 */
enum class BrewTheme(val displayNameResId: Int, val descriptionResId: Int) {
    VELVET_DARK(R.string.theme_velvet_dark, R.string.theme_velvet_dark_desc),
    COOL_BLUE(R.string.theme_cool_blue, R.string.theme_cool_blue_desc),
}

/**
 * 主题管理器
 */
object BrewThemeManager {
    private const val TAG = "BrewThemeManager"
    private const val PREFS_NAME = "brew_theme_prefs"
    private const val KEY_CURRENT_THEME = "current_theme"
    // 第三方配色主题（2026-11-24 配色通道）：JSON 槽位色板随 prefs 持久化——
    // 不依赖 filesDir 里的 meta.json 存活，即便导入目录被清掉也能恢复上次配色
    private const val KEY_CUSTOM_ID = "custom_theme_id"
    private const val KEY_CUSTOM_NAME = "custom_theme_name"
    private const val KEY_CUSTOM_JSON = "custom_theme_colors"

    private lateinit var prefs: SharedPreferences

    private var _currentTheme by mutableStateOf(BrewTheme.COOL_BLUE)
    /** 第三方配色（null = 未启用，走内置枚主题）。mutableStateOf：切换即全局重组 */
    private var _customColors by mutableStateOf<BrewColors?>(null)
    private var _customId: String? = null
    private var _customName: String? = null
    /** 第三方配色的原始槽位色板（用户导入的一手数据；token 回填不落盘到这里） */
    private var _customSlots: Map<String, String> = emptyMap()
    // 阶段 A（2026-11-24）：第三方配色同时注册进 DSH 主题令牌注册表（官方契约），
    // WebView 面板经 buildThemeScript 注入 --dsw-alias-*；disposer 保证「卸载即复原」。
    private var tokenDisposer: (() -> Unit)? = null
    // 阶段 A 第二批：注册表 onChange 订阅（token→Compose 反向派生），init 订阅一次
    private var tokenWatch: (() -> Unit)? = null

    val currentTheme: BrewTheme get() = _currentTheme

    /** 当前激活的第三方配色主题 id（null = 未启用第三方配色） */
    val activeCustomId: String? get() = _customId

    /** 当前激活的第三方配色主题展示名（null = 未启用） */
    val activeCustomName: String? get() = _customName

    /** 是否处于第三方配色模式 */
    val isCustom: Boolean get() = _customColors != null

    /**
     * 当前配色：第三方优先，否则内置枚举
     */
    val currentColors: BrewColors
        get() = _customColors ?: when (_currentTheme) {
            BrewTheme.VELVET_DARK -> VelvetDark
            BrewTheme.COOL_BLUE -> CoolBlue
        }

    /**
     * 初始化（需在 Application 或 MainActivity.onCreate 调用一次）
     */
    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 订阅注册表变更（在恢复配色之前，恢复过程中的 publish 也能触发一次回填）
        startTokenWatch()
        // 默认主题应为冰蓝（COOL_BLUE）。字符串资源 theme_cool_blue_desc 明确标注为"浅蓝冷调默认主题"，
        // 此前默认值误写成 VELVET_DARK，导致首次启动（无保存记录）时启动后不是冰蓝。
        val saved = prefs.getString(KEY_CURRENT_THEME, BrewTheme.COOL_BLUE.name)
        _currentTheme = try {
            BrewTheme.valueOf(saved ?: BrewTheme.COOL_BLUE.name)
        } catch (e: Exception) {
            BrewTheme.COOL_BLUE
        }
        // 恢复第三方配色（若有）：坏 JSON/空色板静默回内置主题
        val customJson = prefs.getString(KEY_CUSTOM_JSON, null)
        val customId = prefs.getString(KEY_CUSTOM_ID, null)
        if (!customJson.isNullOrBlank() && !customId.isNullOrBlank()) {
            runCatching {
                val o = JSONObject(customJson)
                val colors = LinkedHashMap<String, String>()
                for (key in o.keys()) colors[key] = o.getString(key)
                if (colors.size >= 3) {
                    _customSlots = colors
                    _customColors = CustomBrewColors(colors)
                    _customId = customId
                    _customName = prefs.getString(KEY_CUSTOM_NAME, null)
                    // 阶段 A：重启后令牌注册表与配色一起恢复（注册表是内存态，不落盘）
                    syncTokenRegistry(customId, colors)
                }
            }.onFailure { Log.w(TAG, "init: restore custom theme failed: ${it.message}") }
        }
        Log.d(TAG, "init: currentTheme=${_currentTheme.name}, custom=$_customId")
    }

    /** 内置枚主题 → DSH 内置主题 id（注册表恒有 light/dark）。 */
    private fun builtinTokenThemeId(theme: BrewTheme): String = when (theme) {
        BrewTheme.VELVET_DARK -> "dark"
        BrewTheme.COOL_BLUE -> "light"
    }

    /**
     * 把 17 槽位色板注册进令牌注册表并切偏好（阶段 A）。
     * token 由槽位派生（缺失槽位不注入，可降级）；失败只记日志不阻断配色生效——
     * 令牌层是增量能力，不能反过来拖垮 Lab 自身换色。
     */
    private fun syncTokenRegistry(id: String?, colorsHex: Map<String, String>) {
        // 先拆旧注册（幂等）：换主题=注销旧 id 再注册新 id，避免注册表里攒僵尸主题
        tokenDisposer?.let { runCatching { it() } }
        tokenDisposer = null
        if (id == null) return
        runCatching {
            val scheme = DshThemeTokens.colorSchemeFor(colorsHex["bg"] ?: "")
            val disposer = DshThemeTokens.Default.register(
                DshThemeTokens.ThemeDefinition(
                    id = id,
                    colorScheme = scheme,
                    tokens = DshThemeTokens.aliasTokensFromSlots(colorsHex),
                ),
            )
            tokenDisposer = disposer
            DshThemeTokens.Default.setTheme(id)
        }.onFailure { Log.w(TAG, "syncTokenRegistry failed for $id: ${it.message}") }
    }

    /** 切回内置主题时同步令牌注册表（注销第三方主题 + 切内置 light/dark）。 */
    private fun syncTokenBuiltin(theme: BrewTheme) {
        syncTokenRegistry(null, emptyMap())
        runCatching { DshThemeTokens.Default.setTheme(builtinTokenThemeId(theme)) }
            .onFailure { Log.w(TAG, "syncTokenBuiltin failed: ${it.message}") }
    }

    /** 订阅注册表变更（init 调一次；幂等）：token 侧变化反向回填 Compose 色板。 */
    private fun startTokenWatch() {
        if (tokenWatch != null) return
        tokenWatch = DshThemeTokens.Default.onChange { snap -> refreshComposePalette(snap) }
    }

    /**
     * token→Compose 反向派生（阶段 A 第二批）：槽位打底、注册表 token 覆盖。
     * 今天快照里的 token 就是从槽位派生的（回填=同值），视觉零变化；
     * 真正生效在插件经 overrideTokens 运行时改 token 之后——Compose 自动跟手。
     * 只在第三方配色模式下动 `_customColors`；监听器不写注册表，无递归。
     */
    private fun refreshComposePalette(snap: DshThemeTokens.Snapshot) {
        val slots = _customSlots
        if (_customId == null || slots.isEmpty()) return
        _customColors = CustomBrewColors(DshThemeTokens.effectiveSlotPalette(slots, snap.tokens))
    }

    /**
     * 切换主题（内置枚举；会退出第三方配色模式）
     */
    fun switchTheme(theme: BrewTheme) {
        Log.d(TAG, "switchTheme: from=${_currentTheme.name} to=${theme.name}, custom=$_customId")
        _customColors = null
        _customId = null
        _customName = null
        _customSlots = emptyMap()
        prefs.edit()
            .remove(KEY_CUSTOM_ID).remove(KEY_CUSTOM_NAME).remove(KEY_CUSTOM_JSON)
            .putString(KEY_CURRENT_THEME, theme.name)
            .apply()
        _currentTheme = theme
        syncTokenBuiltin(theme)
        Log.d(TAG, "switchTheme: after switch currentTheme=${_currentTheme.name}")
    }

    /**
     * 应用第三方配色主题（2026-11-24 配色通道）：导入器落盘后调用，立即全局换色并持久化。
     * [colorsHex] 为 17 槽位 → #RRGGBB（见 CssThemeParser.SLOTS）。
     */
    fun applyCustomTheme(id: String, name: String, colorsHex: Map<String, String>) {
        Log.d(TAG, "applyCustomTheme: id=$id name=$name slots=${colorsHex.size}")
        _customSlots = colorsHex
        _customColors = CustomBrewColors(colorsHex)
        _customId = id
        _customName = name
        prefs.edit()
            .putString(KEY_CUSTOM_ID, id)
            .putString(KEY_CUSTOM_NAME, name)
            .putString(KEY_CUSTOM_JSON, JSONObject(colorsHex).toString())
            .apply()
        syncTokenRegistry(id, colorsHex)
    }

    /**
     * 回默认配色（一键兜底）：退出第三方模式并回冰蓝。
     */
    fun restoreDefault() {
        Log.d(TAG, "restoreDefault: from custom=$_customId")
        _customColors = null
        _customId = null
        _customName = null
        _customSlots = emptyMap()
        prefs.edit()
            .remove(KEY_CUSTOM_ID).remove(KEY_CUSTOM_NAME).remove(KEY_CUSTOM_JSON)
            .putString(KEY_CURRENT_THEME, BrewTheme.COOL_BLUE.name)
            .apply()
        _currentTheme = BrewTheme.COOL_BLUE
        syncTokenBuiltin(BrewTheme.COOL_BLUE)
    }

    /**
     * 获取所有可用主题
     */
    fun getAllThemes(): List<BrewTheme> = BrewTheme.entries
}
