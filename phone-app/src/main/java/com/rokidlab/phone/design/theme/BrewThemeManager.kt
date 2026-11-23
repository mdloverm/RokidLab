package com.rokidlab.phone.design.theme

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.rokidlab.phone.R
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
                    _customColors = CustomBrewColors(colors)
                    _customId = customId
                    _customName = prefs.getString(KEY_CUSTOM_NAME, null)
                }
            }.onFailure { Log.w(TAG, "init: restore custom theme failed: ${it.message}") }
        }
        Log.d(TAG, "init: currentTheme=${_currentTheme.name}, custom=$_customId")
    }

    /**
     * 切换主题（内置枚举；会退出第三方配色模式）
     */
    fun switchTheme(theme: BrewTheme) {
        Log.d(TAG, "switchTheme: from=${_currentTheme.name} to=${theme.name}, custom=$_customId")
        _customColors = null
        _customId = null
        _customName = null
        prefs.edit()
            .remove(KEY_CUSTOM_ID).remove(KEY_CUSTOM_NAME).remove(KEY_CUSTOM_JSON)
            .putString(KEY_CURRENT_THEME, theme.name)
            .apply()
        _currentTheme = theme
        Log.d(TAG, "switchTheme: after switch currentTheme=${_currentTheme.name}")
    }

    /**
     * 应用第三方配色主题（2026-11-24 配色通道）：导入器落盘后调用，立即全局换色并持久化。
     * [colorsHex] 为 17 槽位 → #RRGGBB（见 CssThemeParser.SLOTS）。
     */
    fun applyCustomTheme(id: String, name: String, colorsHex: Map<String, String>) {
        Log.d(TAG, "applyCustomTheme: id=$id name=$name slots=${colorsHex.size}")
        _customColors = CustomBrewColors(colorsHex)
        _customId = id
        _customName = name
        prefs.edit()
            .putString(KEY_CUSTOM_ID, id)
            .putString(KEY_CUSTOM_NAME, name)
            .putString(KEY_CUSTOM_JSON, JSONObject(colorsHex).toString())
            .apply()
    }

    /**
     * 回默认配色（一键兜底）：退出第三方模式并回冰蓝。
     */
    fun restoreDefault() {
        Log.d(TAG, "restoreDefault: from custom=$_customId")
        _customColors = null
        _customId = null
        _customName = null
        prefs.edit()
            .remove(KEY_CUSTOM_ID).remove(KEY_CUSTOM_NAME).remove(KEY_CUSTOM_JSON)
            .putString(KEY_CURRENT_THEME, BrewTheme.COOL_BLUE.name)
            .apply()
        _currentTheme = BrewTheme.COOL_BLUE
    }

    /**
     * 获取所有可用主题
     */
    fun getAllThemes(): List<BrewTheme> = BrewTheme.entries
}
