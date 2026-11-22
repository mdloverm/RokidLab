package com.rokidlab.phone.glasses

import android.content.Context
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * HUD 预置主题安装器（2026-11-19）：把打包在 assets 里的出厂主题（当前仅「代码人」
 * 数字人形象）静默导入 [HudThemeStore] 主题库，出现在主题管理页，与其他主题同样
 * 可应用/编辑/删除/分享。
 *
 * 版本语义（2026-11-19 v2 起改为按 manifest.version 重导）：
 * - prefs 记录「已安装的预置版本号」；asset 版本 <= 已装版本 → 永不重导（删除即卸载，
 *   用户删除预置主题后不复活）。
 * - asset 版本 > 已装版本 → 视为出厂内容更新：删除同名旧预置后重新导入（覆盖用户
 *   未改过的旧版本）。代价：用户若删过旧版又遇到版本升级会复活新版——按"固件出厂
 *   预设刷新"语义处理，可接受。
 *
 * 导入走 [HudThemeStore.import]（.hudtheme zip = manifest + scene.json + image 副本），
 * 预览缩略图由 import→save 内部渲染落盘，零额外代码。IO 在调用方线程执行。
 */
internal object HudPresetInstaller {
    private const val TAG = "HudPresetInstaller"
    private const val ASSET = "hud_presets/codeman.hudtheme"
    private const val K_INSTALLED_VERSION = "preset_codeman_version"
    private const val PRESET_NAME = "代码人"

    /** App 启动时调一次（LabApplication，后台线程；失败静默——下次启动重试，版本号未落） */
    fun ensureInstalled(context: Context) {
        runCatching {
            val prefs = context.getSharedPreferences("hud_themes_prefs", Context.MODE_PRIVATE)
            val assetVersion = readAssetVersion(context)
            val installed = prefs.getInt(K_INSTALLED_VERSION, 0)
            if (assetVersion <= installed) return
            // 版本升级：先删同名旧预置（import 的 dedupName 会把同名存成 "(2)" 副本，必须清掉）
            HudThemeStore.find(context, PRESET_NAME)?.let { old ->
                HudThemeStore.delete(context, old.id)
                Log.i(TAG, "preset v$installed removed for upgrade")
            }
            val tmp = File(context.cacheDir, "preset_codeman.hudtheme")
            context.assets.open(ASSET).use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            val imported = HudThemeStore.import(context, tmp)
            tmp.delete()
            if (imported == null) {
                Log.w(TAG, "preset theme import failed (bad package?)")
                return
            }
            // 版本号在导入成功后才落盘：失败下次启动重试
            prefs.edit().putInt(K_INSTALLED_VERSION, assetVersion).apply()
            Log.i(TAG, "preset theme installed v$assetVersion: ${imported.id} ${imported.name}")
        }.onFailure { Log.w(TAG, "preset install failed: ${it.message}") }
    }

    /** 读 asset 包内 manifest.json 的 version（缺省 1）。
     *  ⚠️ ASSET 是 zip 文件本身，不能直接当 JSON 解析——必须先解 zip 再读 manifest.json
     *  （2026-11-19 修：旧实现把 zip 字节喂给 JSONObject，永远异常→getOrDefault(1)，
     *  导致 v2~v5 升级全部被 `1 <= installed` 静默跳过、主题永不更新）。 */
    internal fun readVersionFromZip(bytes: ByteArray): Int = runCatching {
        java.util.zip.ZipInputStream(bytes.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name == "manifest.json") {
                    val json = JSONObject(zis.readBytes().decodeToString())
                    return json.optInt("version", 1)
                }
                entry = zis.nextEntry
            }
            1
        }
    }.getOrDefault(1)

    private fun readAssetVersion(context: Context): Int = runCatching {
        context.assets.open(ASSET).use { s -> readVersionFromZip(s.readBytes()) }
    }.getOrDefault(1)
}
