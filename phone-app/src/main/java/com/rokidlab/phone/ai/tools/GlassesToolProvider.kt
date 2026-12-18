package com.rokidlab.phone.ai.tools

import com.rokidlab.phone.R
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.ToolConfirmPolicy

import android.content.Context
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.rokidlab.phone.ai.AiuiAppRegistry
import com.rokidlab.phone.ai.AiuiProject
import com.rokidlab.phone.ai.Calculator
import com.rokidlab.phone.ai.KnowledgeBase
import com.rokidlab.phone.ai.KuwoMusicApi
import com.rokidlab.phone.ai.LocationTools
import com.rokidlab.phone.ai.MusicPlayerController
import com.rokidlab.phone.ai.PhoneTools
import com.rokidlab.phone.ai.ProducedFileSink
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.WeatherTools
import com.rokidlab.phone.ai.WebTools
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.mirror.GlassesMirrorSession
import com.rokidlab.phone.permission.AppForegroundTracker
import com.rokidlab.phone.adb.ui.TimerAction
import com.rokidlab.phone.adb.ui.TimerSchedule
import com.rokidlab.phone.adb.ui.TimerTask
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GlassesToolProvider —— 眼镜设备域（ADB 查询与控制：电量/设备信息/存储/应用列表/启动应用/
 * 应用装停卸/文件浏览与下载）。
 * Phase 4 从 `ToolRegistry.execute` 迁出的该域工具执行分支（逐字搬运，行为不变）。
 */
internal object GlassesToolProvider : ToolProvider {
    private const val TAG = "GlassesToolProvider"

    /** 安装超时：installApk 内部可能有约 20s 的 CXR 会话恢复等待 + 传输安装耗时 */
    private const val INSTALL_TIMEOUT_MS = 120_000L

    /** stop/uninstall 超时：无大流量传输，给会话建立与指令往返留余量 */
    private const val SIMPLE_OP_TIMEOUT_MS = 45_000L

    /** 眼镜文件下载上限：蓝牙 ADB 链路速度有限，base64 膨胀 4/3 后仍要秒级~十秒级完成 */
    private const val MAX_DOWNLOAD_BYTES = 8L * 1024 * 1024

    /**
     * 眼镜端接收页拉起的等待上限（[screen_mirror_glasses] start 分支）。
     *
     * 比 [SIMPLE_OP_TIMEOUT_MS]（45s）短得多：这里只是发一条 `am start`，
     * 不传数据。45s 是给「装/卸包要跑 shell」准备的，用在这里会让失败路径干等一分半。
     */
    private const val GLASSES_MIRROR_LAUNCH_TIMEOUT_MS = 15_000L

    override val toolNames = setOf(
        "get_glasses_status",
        "list_glasses_apps",
        "launch_glasses_app",
        "manage_glasses_app",
        "list_glasses_files",
        "read_glasses_file",
        "download_glasses_file",
        "adb_shell",
        "adb_push",
        "screen_mirror_glasses",
    )

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = "get_glasses_status",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_get_glasses_status_name,
            descriptionRes = R.string.ai_tool_get_glasses_status_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            requiresGlasses = true,
            statusText = "正在查询眼镜状态…",
            schema = toolSchema(
                name = "get_glasses_status",
                description = "查询 Rokid 眼镜整体状态，一次返回：①电量与充电状态；②存储占用（已用/剩余）；③系统信息（型号、厂商、Android/SDK 版本、序列号）。问眼镜自身状况都调本工具（「眼镜还有多少电」「存储还剩多少」「什么型号/版本」）。数值实时读取，不要凭印象回答。⚠️ 查**手机**用 get_phone_status；没说哪端先问一句「手机还是眼镜？」（两台独立设备，电量不通用）。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf<String, Any>(),
                ),
            ),
        ),
        ToolEntry(
            name = "list_glasses_apps",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_list_glasses_apps_name,
            descriptionRes = R.string.ai_tool_list_glasses_apps_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            requiresGlasses = true,
            statusText = "正在查询应用列表…",
            schema = toolSchema(
                name = "list_glasses_apps",
                description = "列出 Rokid **眼镜上**安装的应用。当用户询问眼镜装了哪些应用、有没有某个应用时调用。" +
                    "⚠️ 列出**手机上**的应用请用 list_phone_apps。用户**没说哪一端时先问一句**「要看哪一边的应用列表？」。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "includeSystem" to mapOf("type" to "boolean", "description" to "是否包含系统应用，默认 false"),
                    ),
                ),
            ),
        ),
        ToolEntry(
            name = "launch_glasses_app",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_launch_glasses_app_name,
            descriptionRes = R.string.ai_tool_launch_glasses_app_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            requiresGlasses = true,
            statusText = "正在打开应用…",
            schema = toolSchema(
                name = "launch_glasses_app",
                description = "打开**眼镜上**安装的应用。仅当用户指明眼镜端时（「打开眼镜上的 XX」「戴上眼镜打开 XX」）才调用；" +
                    "⚠️ 用户**没说哪一端时先问一句**「是在手机上打开还是眼镜上打开？」，不要自行选一端。" +
                    "传入用户口中的应用名称（如“小智”“Via”“小游戏”），不需要包名。" +
                    "要打开**手机上**安装的应用请用 open_phone_app。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "appName" to mapOf("type" to "string", "description" to "用户想要打开的应用名称，原样转述用户的话，如“小智”“浏览器”“B站”"),
                    ),
                    "required" to listOf("appName"),
                ),
            ),
        ),
        ToolEntry(
            name = "manage_glasses_app",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_manage_glasses_app_name,
            descriptionRes = R.string.ai_tool_manage_glasses_app_desc,
            // 定档 EXTERNAL + BLOCK：装/卸应用改变眼镜系统状态、卸载不可恢复 —— 与
            // delete_knowledge_doc 同判据（删除/不可逆必须问用户；确认通道不可用即拒）。
            // AIUI 页面路径因此天然拿不到（BLOCK 问不到用户 = Deny），符合“第三方制品
            // 不该能装卸眼镜应用”的边界。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            requiresGlasses = true,
            statusText = "正在管理眼镜应用…",
            summarize = { args ->
                val action = args.optString("action").trim()
                val target = args.optString("appName").trim().ifEmpty { args.optString("packageName").trim() }
                when (action) {
                    "install" -> "把 APK 安装到眼镜（会先确认）"
                    "stop" -> "停止眼镜应用「$target」"
                    "uninstall" -> "卸载眼镜应用「$target」（不可恢复，会先确认）"
                    else -> "管理眼镜应用"
                }
            },
            schema = toolSchema(
                name = "manage_glasses_app",
                description = "安装、停止或卸载 Rokid 眼镜上的应用。action=install：把手机上的 APK 装进眼镜（apkPath 必填，APK 在手机存储的绝对路径，如 /sdcard/Download/xxx.apk；不确定先用 list_files(scope=\"downloads\") 查，也可让用户放进「下载」目录）；action=stop：强停运行中的应用；action=uninstall：卸载（不可恢复）。stop/uninstall 靠 appName（用户口中的应用名，原样转述）或 packageName（list_glasses_apps 列出）定位。\n" +
                    "⚠️ 装与卸都**先向用户确认**；卸载前先复述应用名，确认后再动手。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("install", "stop", "uninstall"),
                            "description" to "install=安装 APK 到眼镜；stop=停止应用；uninstall=卸载应用",
                        ),
                        "apkPath" to mapOf(
                            "type" to "string",
                            "description" to "action=install 必填：APK 在手机存储里的绝对路径，如 /sdcard/Download/demo.apk",
                        ),
                        "appName" to mapOf(
                            "type" to "string",
                            "description" to "action=stop/uninstall 时优先使用：用户口中的应用名称，原样转述",
                        ),
                        "packageName" to mapOf(
                            "type" to "string",
                            "description" to "可选：确切包名（来自 list_glasses_apps）；传了就不再按 appName 匹配",
                        ),
                    ),
                    "required" to listOf("action"),
                ),
            ),
        ),
        ToolEntry(
            name = "list_glasses_files",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_list_glasses_files_name,
            descriptionRes = R.string.ai_tool_list_glasses_files_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            requiresGlasses = true,
            statusText = "正在查看眼镜文件…",
            schema = toolSchema(
                name = "list_glasses_files",
                description = "列出 Rokid **眼镜**存储里某个目录的内容（文件名、类型、大小、修改时间）。用户问“眼镜里有什么文件/照片”时先调本工具看路径；要把某个文件拿到手机上用 download_glasses_file，要看文本内容用 read_glasses_file。" +
                    "⚠️ 列出**手机**上的文件请用 list_files。用户**没说哪一端时先问一句**「是手机里的文件还是眼镜里的？」。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "path" to mapOf("type" to "string", "description" to "眼镜存储里的目录路径，如 /sdcard/DCIM/Camera；默认 /sdcard/"),
                    ),
                ),
            ),
        ),
        ToolEntry(
            name = "read_glasses_file",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_read_glasses_file_name,
            descriptionRes = R.string.ai_tool_read_glasses_file_desc,
            risk = ToolRisk.READ_ONLY,
            sideEffect = false,
            requiresGlasses = true,
            statusText = "正在读取眼镜文件…",
            schema = toolSchema(
                name = "read_glasses_file",
                description = "读取 Rokid **眼镜**存储里一个**文本**文件的内容（日志、配置、txt/json/csv 等）。路径先用 list_glasses_files 查。图片/音频等二进制文件读出来是乱码，拿到手机用 download_glasses_file。" +
                    "⚠️ 读**手机**上的文本文件请用 read_text_file / read_code_file。用户**没说哪一端时先问一句**「是手机里的文件还是眼镜里的？」。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "path" to mapOf("type" to "string", "description" to "眼镜存储里的文件绝对路径，如 /sdcard/log.txt"),
                        "maxChars" to mapOf(
                            "type" to "integer",
                            "description" to "最多返回的字符数，默认 8000，上限 20000；超出会截断并注明",
                            "minimum" to 500,
                            "maximum" to 20000,
                        ),
                    ),
                    "required" to listOf("path"),
                ),
            ),
        ),
        ToolEntry(
            name = "download_glasses_file",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_download_glasses_file_name,
            descriptionRes = R.string.ai_tool_download_glasses_file_desc,
            // 只是把眼镜上的文件拷到手机下载目录（本机可撤销），不是外发 —— LOCAL 档，
            // 与 save_code_file / unzip_file 同判据；不要升 EXTERNAL（每次拷个照片都要确认太烦）。
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            requiresGlasses = true,
            statusText = "正在从眼镜下载文件…",
            schema = toolSchema(
                name = "download_glasses_file",
                description = "把 Rokid 眼镜存储里的一个文件（照片/录音/日志等）拷贝到手机「下载」目录，用户在手机文件管理器里就能看到。路径先用 list_glasses_files 查（“眼镜里那张照片传给我”就靠它）。⚠️ 只支持 ≤8MB 的文件（蓝牙链路速度有限），更大的文件如实告知暂不支持。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "path" to mapOf("type" to "string", "description" to "眼镜存储里的文件绝对路径，如 /sdcard/DCIM/Camera/IMG_001.jpg"),
                        "fileName" to mapOf("type" to "string", "description" to "可选：保存到手机时的文件名，默认沿用原文件名"),
                    ),
                    "required" to listOf("path"),
                ),
            ),
        ),
        ToolEntry(
            name = "adb_shell",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_adb_shell_name,
            descriptionRes = R.string.ai_tool_adb_shell_desc,
            // 任意 shell 命令 = 可以改眼镜系统任意状态（settings put / pm / rm…），
            // 定档 EXTERNAL + BLOCK：与 manage_glasses_app 同判据——动眼镜系统必须有明确确认，
            // 问不到用户（无人值守/AIUI 页面）一律拒。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            requiresGlasses = true,
            statusText = "正在执行眼镜命令…",
            summarize = { args ->
                val cmd = args.optString("command").trim().take(40)
                if (cmd.isNotBlank()) "在眼镜上执行：$cmd" else "执行眼镜 Shell 命令"
            },
            schema = toolSchema(
                name = "adb_shell",
                description = "在 Rokid 眼镜上执行任意 adb shell 命令并返回原始输出。适用场景：诊断查询（dumpsys/logcat/ps/df/settings get/system properties）、文件操作（ls/cat/cp/rm/mkdir）、应用管理（pm list/am start/monkey）、系统设置（settings put）等。已有专用工具时优先用专用工具（查应用列表用 list_glasses_apps、查状态用 get_glasses_status、看文件用 list_glasses_files）。⚠️ 会先向用户确认；输出超过 4000 字符会截断。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "command" to mapOf(
                            "type" to "string",
                            "description" to "要在眼镜上执行的 shell 命令（不含 adb shell 前缀），如 dumpsys battery、settings get global adb_enabled、ls -la /sdcard/",
                        ),
                        "timeoutMs" to mapOf(
                            "type" to "integer",
                            "description" to "超时毫秒数，默认 15000，上限 60000。长命令（logcat 抓取等）可适当调大",
                        ),
                    ),
                    "required" to listOf("command"),
                ),
            ),
        ),
        ToolEntry(
            name = "adb_push",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_adb_push_name,
            descriptionRes = R.string.ai_tool_adb_push_desc,
            // 手机→眼镜的文件写入改变眼镜存储状态、且不在本机（不可直接撤销）⇒ EXTERNAL + BLOCK，
            // 与 manage_glasses_app(install) 同判据。
            risk = ToolRisk.EXTERNAL_SIDE_EFFECT,
            confirmPolicy = ToolConfirmPolicy.BLOCK,
            sideEffect = true,
            requiresGlasses = true,
            statusText = "正在推送文件到眼镜…",
            summarize = { args ->
                val local = args.optString("localPath").trim().substringAfterLast('/')
                val remote = args.optString("remotePath").trim()
                when {
                    local.isNotBlank() && remote.isNotBlank() -> "推送 $local → 眼镜:$remote"
                    else -> "推送文件到眼镜"
                }
            },
            schema = toolSchema(
                name = "adb_push",
                description = "把手机存储里的一个文件推送到 Rokid 眼镜存储的指定路径（如配置、脚本、小文件）。localPath 是手机上的绝对路径（不确定先用 list_files 查；「下载」目录的文件也可用 scope=\"downloads\"）。remotePath 是眼镜端目标绝对路径（目录不存在会自动创建）。⚠️ 上限 8MB（蓝牙链路较慢，大文件需要一两分钟）；会先向用户确认。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "localPath" to mapOf(
                            "type" to "string",
                            "description" to "手机上源文件的绝对路径，如 /sdcard/Download/config.json",
                        ),
                        "remotePath" to mapOf(
                            "type" to "string",
                            "description" to "眼镜端目标文件的绝对路径，如 /sdcard/Download/config.json",
                        ),
                    ),
                    "required" to listOf("localPath", "remotePath"),
                ),
            ),
        ),
        ToolEntry(
            name = "screen_mirror_glasses",
            group = ToolRegistry.DOMAIN_GLASSES,
            displayNameRes = R.string.ai_tool_screen_mirror_glasses_name,
            descriptionRes = R.string.ai_tool_screen_mirror_glasses_desc,
            // ⚠️ 与 phone 域的 `screen_mirror`（手机→眼镜）是**两个方向**，别混：
            //   screen_mirror        = 把手机画面投到眼镜（MediaProjection 授权）
            //   screen_mirror_glasses = 把眼镜画面投到手机（ADB scrcpy 通道，无授权障碍）
            // LOCAL_SIDE_EFFECT + sideEffect：它会占住一条长期 ADB 会话（LONG_LIVED 租约）
            // 且在手机上开一个全屏 Activity —— 本机可撤销、不外发 ⇒ LOCAL 档（判据同 screen_mirror）。
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            requiresGlasses = true,
            statusText = "正在处理眼镜投屏…",
            summarize = { args ->
                when (args.optString("action").lowercase()) {
                    "stop" -> "停止眼镜投屏"
                    "status" -> "查询眼镜投屏状态"
                    else -> "开始眼镜投屏"
                }
            },
            schema = toolSchema(
                name = "screen_mirror_glasses",
                description = "把 Rokid **眼镜**屏幕实时投到**手机**上（或停止、查状态）。" +
                    "action=\"start\"：手机打开投屏页并连眼镜（⚠️ 首次连接约 5~15 秒，App 不在前台会失败并如实告知）；" +
                    "action=\"stop\"：断开并关掉手机投屏页；action=\"status\"：只报状态，不改任何东西。" +
                    "用户说「把眼镜画面投到手机上」「眼镜投屏」「别投了」时调用。" +
                    "⚠️ 与 screen_mirror 方向相反（那个是**手机**投**眼镜**）——没说清哪端先问一句「眼镜投手机，还是手机投眼镜？」",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "action" to mapOf(
                            "type" to "string",
                            "enum" to listOf("start", "stop", "status"),
                            "description" to "start=开始把眼镜画面投到手机；stop=停止；status=只看当前状态",
                        ),
                    ),
                    "required" to listOf("action"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            // 电量 / 存储 / 设备信息三合一（原 get_glasses_battery + get_glasses_storage +
            // get_glasses_device_info）：三者是同一个数据源（同一台眼镜的 ADB 查询）、同属只读，
            // 拆成三个工具只会让模型漏查用户真正想知道的项。一次全返回，代价是几条多余文本。
            "get_glasses_status" -> synchronized(ToolRegistry.adbLock) {
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法查询眼镜状态"
                try {
                    val sb = StringBuilder()

                    // ① 电量
                    val battRaw = runCatching { client.getBatteryInfo() }.getOrNull()
                    val level = battRaw?.let { Regex("level: (\\d+)").find(it)?.groupValues?.get(1) }
                    val status = when (battRaw?.let { Regex("status: (\\d+)").find(it)?.groupValues?.get(1) }) {
                        "2" -> "正在充电"
                        "3" -> "放电中"
                        "4" -> "未充电"
                        "5" -> "已充满"
                        else -> "未知"
                    }
                    val powered = when {
                        battRaw == null -> "未知"
                        battRaw.contains("AC powered: true") || battRaw.contains("USB powered: true") -> "已接电源"
                        else -> "未接电源"
                    }
                    sb.append("【电量】").append(level ?: "未知").append("%，状态：").append(status)
                        .append("（").append(powered).append("）\n")

                    // ② 存储
                    val df = runCatching { client.executeShellCommand("df -h /sdcard /data 2>/dev/null") }.getOrNull()
                    sb.append("【存储】").append(df?.trim()?.ifBlank { "未获取到" } ?: "未获取到").append('\n')

                    // ③ 设备信息（脱敏：ro.serialno 值替换为 [已隐藏]，避免序列号泄露给 AI/日志）
                    val info = runCatching { client.getDeviceInfo() }.getOrNull()
                    val masked = info?.replace(Regex("(ro\\.serialno): .*")) { "${it.groupValues[1]}: [已隐藏]" }
                    sb.append("【设备信息】\n").append(masked?.trim()?.ifBlank { "未获取到" } ?: "未获取到")

                    sb.toString()
                } finally {
                    // 常驻复用共享 ADB 连接（CxrLHiRokidSession 缓存）：不再用后即断，
                    // 避免 AI 工具循环每次执行都重建 TCP+RFCOMM+ADB 鉴权造成隧道风暴。
                    // 连接失败/断线时 getAdbShellClient 检测 isConnected=false 会自动重建。
                }
            }

            "list_glasses_apps" -> synchronized(ToolRegistry.adbLock) {
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法列出应用"
                try {
                    val includeSystem = args.optBoolean("includeSystem", false)
                    val packages = client.listPackages(includeSystem)
                    if (packages.isEmpty()) {
                        "眼镜上没有安装第三方应用"
                    } else {
                        packages.take(20).joinToString("\n")
                    }
                } finally {
                    // 常驻复用共享 ADB 连接，不用后即断（原因见 get_glasses_status）
                }
            }

            "launch_glasses_app" -> synchronized(ToolRegistry.adbLock) {
                val appName = args.optString("appName").trim()
                if (appName.isEmpty()) return "请提供要打开的应用名称"
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法打开应用"
                try {
                    val installed = client.listPackages(false)
                    val pkg = ToolRegistry.matchPackage(appName, installed, context)
                        ?: return "没有找到“$appName”。眼镜上已安装的应用：${installed.joinToString("、")}"
                    val result = client.launchApp(pkg)
                    // launchApp 失败会返回 "Failed: ..." 前缀，不能照常回复「已打开」
                    if (result.startsWith("Failed")) {
                        "打开 $appName（$pkg）失败，请稍后重试"
                    } else {
                        "已为你打开 $appName（$pkg）"
                    }
                } finally {
                    // 常驻复用共享 ADB 连接，不用后即断（原因见 get_glasses_status）
                }
            }

            "manage_glasses_app" -> {
                val action = args.optString("action").trim().lowercase()
                val app = context.applicationContext as? LabApplication
                    ?: return "应用上下文异常"
                val dc = app.cxrL.deviceControl
                when (action) {
                    "install" -> {
                        val apkPath = args.optString("apkPath").trim()
                        if (apkPath.isEmpty()) {
                            return "action=install 需要 apkPath：APK 在手机存储里的绝对路径" +
                                "（如 /sdcard/Download/demo.apk；可先用 list_files(scope=\"downloads\") 查看下载目录）"
                        }
                        val apk = File(apkPath)
                        if (!apk.isFile) {
                            return "找不到 APK 文件：$apkPath。请用 list_files(scope=\"downloads\") 确认实际路径，" +
                                "或让用户把 APK 放进手机「下载」目录后再试"
                        }
                        if (!apk.name.endsWith(".apk", ignoreCase = true)) {
                            return "「${apk.name}」不是 .apk 文件，请确认路径指向安装包本身"
                        }
                        // installApk 内部处理 CXR 会话恢复等待（约 20s+），异步回调 → 闩桥接同步
                        val ok = awaitDeviceResult(INSTALL_TIMEOUT_MS) { dc.installApk(apk, it) }
                        if (ok) "已把「${apk.name}」安装到眼镜"
                        else "安装失败：常见原因是眼镜未连接或 CXR 服务未就绪（约需 20 秒重启），请稍后重试"
                    }
                    "stop", "uninstall" -> {
                        val pkg = resolvePackageName(context, args)
                            ?: return "没有找到「${args.optString("appName")}」。请先用 list_glasses_apps " +
                                "确认应用是否存在，并传它列出的包名"
                        val ok = if (action == "stop") {
                            awaitDeviceResult(SIMPLE_OP_TIMEOUT_MS) { dc.stopApp(pkg, it) }
                        } else {
                            awaitDeviceResult(SIMPLE_OP_TIMEOUT_MS) { dc.uninstallApp(pkg, it) }
                        }
                        if (!ok) {
                            "操作失败：请确认眼镜已连接后重试"
                        } else if (action == "stop") {
                            "已停止眼镜应用 $pkg"
                        } else {
                            "已从眼镜卸载 $pkg"
                        }
                    }
                    else -> "action 只支持 install / stop / uninstall，收到的是「$action」"
                }
            }

            "list_glasses_files" -> synchronized(ToolRegistry.adbLock) {
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法查看眼镜文件"
                val path = args.optString("path").trim().ifEmpty { "/sdcard/" }
                val raw = runCatching { client.executeShellCommand("ls -la ${shellQuote(path)} 2>/dev/null") }
                    .getOrNull().orEmpty()
                val entries = parseLsLa(raw)
                if (entries.isEmpty()) {
                    "目录为空、路径不存在或 ADB 未连接：$path（可先列 /sdcard/ 确认眼镜存储结构）"
                } else {
                    entries.take(40).joinToString("\n") { e ->
                        val kind = if (e.third) "[目录]" else "[${humanSize(e.second)}]"
                        "$kind ${e.first}"
                    } + if (entries.size > 40) "\n（仅显示前 40 项，共 ${entries.size} 项）" else ""
                }
            }

            "read_glasses_file" -> synchronized(ToolRegistry.adbLock) {
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法读取眼镜文件"
                val path = args.optString("path").trim()
                if (path.isEmpty()) return "请提供要读取的眼镜文件路径（先用 list_glasses_files 查）"
                val maxChars = args.optInt("maxChars", 8000).coerceIn(500, 20000)
                val sizeRaw = runCatching { client.executeShellCommand("wc -c < ${shellQuote(path)} 2>/dev/null") }
                    .getOrNull()?.trim()?.toLongOrNull()
                // maxChars 语义是"字符数"：UTF-8 中文每字 3 字节，head -c $maxChars 只能拿到约 1/3，
                // 且截断可能落在多字节序列中间产生残缺字节（被下面的二进制启发式误判成二进制文件）。
                // 先按 4 字节/字符的上限取，再在 Kotlin 侧按字符精确截断
                val headBytes = maxChars * 4L
                val content = runCatching {
                    client.executeShellCommand("head -c $headBytes ${shellQuote(path)} 2>/dev/null")
                }.getOrNull().orEmpty()
                if (content.isBlank() && (sizeRaw == null || sizeRaw == 0L)) {
                    return "读不到内容：文件不存在、为空或无法访问（$path）"
                }
                val truncated = content.length > maxChars || (sizeRaw != null && sizeRaw > headBytes)
                val head = (if (content.length > maxChars) content.take(maxChars) else content) +
                    if (truncated) "\n\n（文件共 $sizeRaw 字节，已截断到前 $maxChars 字符）" else ""
                if (head.any { it.code < 32 && it != '\n' && it != '\r' && it != '\t' }) {
                    head + "\n\n（内容包含不可见/二进制字节 —— 这可能是二进制文件，文本会显示为乱码；图片等请用 download_glasses_file 拿到手机）"
                } else {
                    head
                }
            }

            "download_glasses_file" -> synchronized(ToolRegistry.adbLock) {
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法下载眼镜文件"
                val path = args.optString("path").trim()
                if (path.isEmpty()) return "请提供要下载的眼镜文件路径（先用 list_glasses_files 查）"
                val sizeRaw = runCatching { client.executeShellCommand("wc -c < ${shellQuote(path)} 2>/dev/null") }
                    .getOrNull()?.trim()?.toLongOrNull()
                if (sizeRaw != null && sizeRaw > MAX_DOWNLOAD_BYTES) {
                    return "文件 ${humanSize(sizeRaw)} 超过 8MB 上限（蓝牙链路速度有限），暂不支持；" +
                        "可建议用户用眼镜配套的文件管理功能传大文件"
                }
                val b64 = runCatching { client.executeShellCommand("base64 ${shellQuote(path)} 2>/dev/null") }
                    .getOrNull().orEmpty().replace("\\s".toRegex(), "")
                if (b64.isEmpty()) {
                    return "读不到文件内容：路径不存在或无法访问（$path）"
                }
                val bytes = runCatching { android.util.Base64.decode(b64, android.util.Base64.NO_WRAP) }
                    .getOrElse {
                        Log.w(TAG, "download_glasses_file base64 decode failed: ${it.message}")
                        return "文件内容解码失败（base64 损坏），请重试"
                    }
                val fileName = args.optString("fileName").trim()
                    .ifEmpty { path.trimEnd('/').substringAfterLast('/') }
                val saved = runCatching { writeBytesToDownloads(context, fileName, bytes) }
                    .getOrElse {
                        Log.w(TAG, "download_glasses_file save failed: ${it.message}")
                        return "保存到手机下载目录失败（${it.message}），请稍后重试"
                    }
                // ★ 产物回报（2026-10-17 二轮审计修）：产物在下载目录，路径不出现在参数里
                //   （文件名经 sanitize / MediaStore 改名）⇒ ARTIFACT_SPECS 推不出来，
                //   由这里在**写成功之后**回报真实绝对路径，过程行才会出现可点芯片
                //   （与 zip_files / save_summary_txt 同一通道，同一线程前提见 ProducedFileSink）。
                ProducedFileSink.record(saved, saved.substringAfterLast('/'))
                "已把眼镜上的 ${bytes.size / 1024}KB 文件下载到手机「下载」目录：$saved"
            }

            // ── ADB 原语（2026-12-18 对话闭环第二批）：任意 shell + 推文件 ──
            "adb_shell" -> synchronized(ToolRegistry.adbLock) {
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法执行命令"
                val command = args.optString("command").trim()
                if (command.isEmpty()) return "请提供要在眼镜上执行的 shell 命令"
                val timeoutMs = args.optInt("timeoutMs", 15_000).coerceIn(1_000, 60_000)
                val out = runCatching { client.executeShellCommand(command, timeoutMs) }
                    .getOrElse { return "命令执行失败：${it.message ?: it.javaClass.simpleName}" }
                val trimmed = out.trim()
                when {
                    // executeShellCommand 内部吞异常并返回空串 + 标记会话死亡：空输出时用
                    // isConnected 区分「命令本就无输出」与「链路/会话断了」。
                    trimmed.isEmpty() && !client.isConnected() ->
                        "命令执行失败：眼镜 ADB 连接已断开（请检查眼镜连接与 ADB 授权后重试）"
                    trimmed.isEmpty() -> "命令执行完成，无输出"
                    trimmed.length > 4000 -> trimmed.take(4000) + "\n…（输出已截断，共 ${trimmed.length} 字符）"
                    else -> trimmed
                }
            }

            "adb_push" -> synchronized(ToolRegistry.adbLock) {
                val client = ToolRegistry.adbClient(context) ?: return "眼镜 ADB 连接失败，无法推送文件"
                val localPath = args.optString("localPath").trim()
                val remotePath = args.optString("remotePath").trim()
                if (localPath.isEmpty() || remotePath.isEmpty()) {
                    return "localPath 与 remotePath 都必填（手机源文件绝对路径 → 眼镜目标绝对路径）"
                }
                val src = File(localPath)
                if (!src.isFile) return "手机上找不到文件：$localPath（可先用 list_files 确认路径）"
                if (src.length() > MAX_DOWNLOAD_BYTES) {
                    return "文件 ${humanSize(src.length())} 超过 8MB 上限（蓝牙链路速度有限），暂不支持"
                }
                // 远端目录确保存在
                val remoteDir = remotePath.substringBeforeLast('/')
                if (remoteDir.isNotEmpty() && remoteDir != "/") {
                    runCatching { client.executeShellCommand("mkdir -p ${shellQuote(remoteDir)}") }
                }
                // 分块 base64 写入（口径同 AdbFileManagerClient.uploadFileShell：首块 >、后续 >>、最后 wc -c 对账）
                val chunkSize = 64 * 1024
                var first = true
                src.inputStream().use { fis ->
                    val buffer = ByteArray(chunkSize)
                    while (true) {
                        val read = fis.read(buffer)
                        if (read <= 0) break
                        val b64 = android.util.Base64.encodeToString(buffer.copyOf(read), android.util.Base64.NO_WRAP)
                        val redirect = if (first) ">" else ">>"
                        val cmd = "echo '$b64' | base64 -d $redirect ${shellQuote(remotePath)}"
                        val ok = runCatching { client.executeShellCommand(cmd, 30_000) }.isSuccess
                        if (!ok) return "推送中断：写入分块失败，请检查眼镜连接后重试"
                        first = false
                    }
                }
                // 字节对账：半截包绝不报成功
                val remoteSize = runCatching {
                    client.executeShellCommand("wc -c < ${shellQuote(remotePath)} 2>/dev/null")
                }.getOrNull()?.trim()?.toLongOrNull() ?: -1L
                if (remoteSize != src.length()) {
                    return "推送未完成：远端落盘 $remoteSize 字节 ≠ 本地 ${src.length()} 字节（链路中断），请重试"
                }
                "已把 ${src.name}（${humanSize(src.length())}）推送到眼镜：$remotePath"
            }

            // ── 眼镜 → 手机 实时投屏（2026-10-18 审计 M5 落地）──
            // 与 phone 域 `screen_mirror`（手机→眼镜）方向相反、无 MediaProjection 授权问题。
            // 三条前置按「能不能做到」如实说，不假装成功（判据同 screen_mirror 的 start 分支：
            // 「授权了」不等于「投上了」，所以这里也轮询确认而不是拉起即报成功）。
            "screen_mirror_glasses" -> runGlassesMirror(context, args.optString("action").trim().lowercase())

        else -> throw IllegalArgumentException("未知工具: $name")
        }
    }

    /**
     * `screen_mirror_glasses` 的执行体（start / stop / status）。
     *
     * ⚠️ 为什么不直接把 `MainActivity.startScreenMirror()` 拿来用：它是 **Activity 的成员方法**，
     *   依赖 `cxrL`（MainActivity 在 onCreate 里 lateinit 初始化的会话对象）与自身的 state，
     *   而工具跑在任意后台线程上、拿不到 MainActivity 实例。所以这里走
     *   `LabApplication.cxrL`（同 PhoneToolProvider.screen_mirror 的做法）+
     *   `FLAG_ACTIVITY_NEW_TASK` 自行拉起投屏页。
     *
     * ⚠️ 状态查询是**只读快照**：镜像页的状态机 [com.rokidlab.phone.feature.ScreenMirrorStateHolder]
     *   是 **Activity-handle 模式**（每个 Activity 一份），工具侧拿不到实例 ⇒
     *   这里改为「镜像页是否在任务栈里」这一**弱信号**，并在文案里说清它只是"页面开着"，
     *   不等于"正在串流"（连接可能已失败而页面还在）。**宁可少报也不谎报。**
     */
    private fun runGlassesMirror(context: Context, action: String): String {
        val app = context.applicationContext
        // ⚠️ 必须转 LabApplication 才拿得到 cxrL：它是 Application 上的 lateinit 会话对象
        // （MainActivity 另有一份自己的，那是 Activity 作用域、工具拿不到）。
        val lab = app as? LabApplication ?: return "应用上下文异常（不是 LabApplication），无法处理投屏"
        // ⚠️ 用 `return when` + 分支内裸 `return`（非局部返回）而不是表达式式 `when`：
        //   start 分支有 4 处「前置不满足就如实说明并退出」，用表达式写会变成
        //   `if/else if` 链或 `?: let`，可读性反而更差。这里的 return 直接从本函数返回，
        //   语义与 phone 域 `screen_mirror` 的分支写法一致（便于两处对照）。
        return when (action) {
            "status" -> {
                val running = GlassesMirrorSession.isPageOpen()
                return if (running) {
                    "眼镜投屏页当前是打开状态。（这只能说明页面在、串流可能已经中断——" +
                        "画面黑屏或停在错误页时请让用户点一下重试。）"
                } else {
                    "眼镜投屏页当前没有打开。"
                }
            }

            "stop" -> {
                if (!GlassesMirrorSession.isPageOpen()) return "当前没有在进行眼镜投屏，无需停止"
                return if (GlassesMirrorSession.requestClose(app)) {
                    "已停止眼镜投屏，手机上的投屏页已关闭"
                } else {
                    "没能关闭投屏页：请让用户直接按手机上的返回键（投屏页在后台时系统可能拦了关闭请求）"
                }
            }

            "start" -> {
                if (GlassesMirrorSession.isPageOpen()) {
                    return "眼镜投屏页已经在打开了，无需重复开启（要停止请用 action=stop）"
                }
                // ADB 可达性前置：页面自己会走 MirrorCoordinator 再解析一次路由（RULES §12.11 租约），
                // 这里先探一次只为**别把页面打开后才黑屏** —— 打不开就直接如实说。
                val reachable = runCatching { ToolRegistry.adbClient(context) }.getOrNull() != null
                if (!reachable) {
                    return "眼镜 ADB 连接失败，无法开始眼镜投屏：请先确认眼镜已连上手机"
                }
                // 前台约束：投屏页是全屏 Activity，从后台用 NEW_TASK 拉起在部分机型上会被系统拦。
                // 与 screen_mirror 的 MediaProjection 分支同款做法：不能做就如实说，不硬拉。
                if (!AppForegroundTracker.isForeground) {
                    return "开始眼镜投屏需要在手机上打开投屏页：请先切到乐奇 App，我再重新开始"
                }
                val launched = awaitDeviceResult(GLASSES_MIRROR_LAUNCH_TIMEOUT_MS) { cb ->
                    lab.cxrL.launchApp(
                        "com.rokidlab.rokidlink",
                        activityClass = ".ScreenMirrorIntentActivity",
                        onLaunchResult = cb,
                    )
                }
                if (!launched) {
                    return "眼镜端接收页拉起失败（眼镜未连接或 RokidLink 版本过旧），投屏未开始"
                }
                // 眼镜端已就绪 → 拉起手机投屏页（它自己会解析路由、取 ADB 租约、解码）
                return if (GlassesMirrorSession.launch(app)) {
                    "眼镜投屏已开始，手机上打开了投屏页，首次连接约需 5~15 秒出画面"
                } else {
                    "眼镜端已就绪，但没能打开手机上的投屏页：请确认乐奇 App 在前台后重试"
                }
            }

            else -> "action 只支持 \"start\"、\"stop\" 或 \"status\"（收到「${action.ifEmpty { "空" }}」）"
        }
    }

    /**
     * 把 DeviceControlService 的**异步回调**桥接成工具执行所需的同步返回。
     *
     * 为什么不用 runBlocking 挂协程：底层回调走的是 CXR 会话自己的线程模型，
     * 闩锁 + 超时最小侵入（installApk 内部还有约 20s 的会话恢复等待，超时要给足）。
     * 超时按「未成功」处理并如实回复 —— 绝不把「没等到结果」说成「已完成」。
     */
    private inline fun awaitDeviceResult(timeoutMs: Long, op: (((Boolean) -> Unit)) -> Unit): Boolean {
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        op { ok ->
            result.set(ok)
            latch.countDown()
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result.get()
    }

    /** stop/uninstall 的目标定位：packageName 优先，其次按 appName 在已装列表里模糊匹配 */
    private fun resolvePackageName(context: Context, args: JSONObject): String? {
        args.optString("packageName").trim().takeIf { it.isNotEmpty() }?.let { return it }
        val appName = args.optString("appName").trim()
        if (appName.isEmpty()) return null
        val client = ToolRegistry.adbClient(context) ?: return null
        val installed = synchronized(ToolRegistry.adbLock) {
            runCatching { client.listPackages(false) }.getOrDefault(emptyList())
        }
        return ToolRegistry.matchPackage(appName, installed, context)
    }

    /** 解析眼镜 `ls -la` 输出 → (名字, 大小, 是否目录)，跳过 total 行与 ./.. */
    private fun parseLsLa(raw: String): List<Triple<String, Long, Boolean>> {
        val regex = Regex(
            "^([-dlbc][rwxsStT+\\-.]{9,})\\s+\\S+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+" +
                "\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}\\s+(.+)$",
        )
        return raw.lineSequence().mapNotNull { line ->
            val m = regex.find(line.trim()) ?: return@mapNotNull null
            val name = m.groupValues[3].trim()
            if (name == "." || name == "..") return@mapNotNull null
            Triple(name, m.groupValues[2].toLongOrNull() ?: 0L, m.groupValues[1].startsWith("d"))
        }.toList()
    }

    /** 单引号 shell 转义（眼镜 ADB shell 路径含空格/特殊字符时必须） */
    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1 shl 20 -> "%.1fMB".format(Locale.US, bytes / 1048576.0)
        bytes >= 1 shl 10 -> "%.1fKB".format(Locale.US, bytes / 1024.0)
        else -> "${bytes}B"
    }

    /**
     * 二进制落盘到系统下载目录（API29+ MediaStore.Downloads，文件管理器可见；
     * 低版本退化为应用专属下载目录，免存储权限 —— 与 WebTools.writeToDownloads 同口径）。
     * @return 给用户看的展示路径/文件名
     */
    private fun writeBytesToDownloads(context: Context, fileName: String, bytes: ByteArray): String {
        val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), " ")
            .trim().take(80).ifBlank { "glasses_file" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver
                .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw java.io.IOException("无法在下载目录创建文件")
            context.contentResolver.openOutputStream(uri)?.use { os -> os.write(bytes) }
                ?: throw java.io.IOException("无法写入文件内容")
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            // ★ 2026-10-17 二轮审计修：回查**最终**显示名再拼绝对路径（与
            //   FileWorkspace.downloadAbsPath 同一口径）。原先只返回 safeName ——
            //   一是它不是路径（产物登记 requireAbsolute 会静默丢掉），
            //   二是同名冲突时 MediaStore 会改名（"x (1).jpg"），不回查就登记错对象。
            val finalName = context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: safeName
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                finalName,
            ).absolutePath
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: context.filesDir
            val file = File(dir, safeName)
            file.writeBytes(bytes)
            file.absolutePath
        }
    }
}
