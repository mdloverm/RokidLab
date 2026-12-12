package com.rokidlab.phone.ai.tools

import android.content.Context
import android.util.Log
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.CallStyle
import com.rokidlab.phone.ai.ResultStyle
import com.rokidlab.phone.ai.ToolContentTrust
import com.rokidlab.phone.ai.ToolPresentation
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.ai.OutputStyle
import com.rokidlab.phone.platform.ApkBuilder
import com.rokidlab.phone.platform.ApkToolchain
import com.rokidlab.phone.platform.ProotInstaller
import com.rokidlab.phone.platform.ProotShell
import org.json.JSONObject

/**
 * APK 编译工具 —— 在本机 Linux 容器里用 Ubuntu 原生工具链构建 Android APK。
 *
 * ## 为什么单独成 Provider 而不是塞进 ShellToolProvider
 * build_apk 与 run_shell 的本质区别：
 *  - run_shell 是**任意命令**，执行面完全开放，模型要自己拼命令、自己判断路径是否正确、
 *    自己解析输出；
 *  - build_apk 是**结构化封装**：模型只需要传 projectPath + variant + 是否推眼镜，
 *    剩下的（工具链是否就绪、流水线各阶段、超时、APK 定位、推眼镜）全部由工具内部处理。
 *    模型少了一层"跑对命令"的心智负担，用户看到的是"正在编译"而不是一条流水线命令。
 *
 * ## 编译链（详见 [ApkBuilder]）
 * aapt → javac → D8(r8.jar) → aapt 打包 → zipalign → apksigner，全部来自 apt 装的标准工具，
 * 不再依赖 mkapk（它在 Ubuntu proot 里跑不起来，且会把 dpkg 状态弄坏）。
 *
 * ## risk 与 confirmPolicy
 *  - 编译在容器里跑（LOCAL_SIDE_EFFECT），可丢弃；
 *  - pushToGlasses=true 时走 CXR-L 推眼镜（EXTERNAL_SIDE_EFFECT），但它是编译的自然延续。
 */
internal object BuildApkToolProvider : ToolProvider {

    private const val TAG = "BuildApkTool"

    const val TOOL_BUILD = "build_apk"

    override val toolNames = setOf(TOOL_BUILD)

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = TOOL_BUILD,
            group = ToolRegistry.DOMAIN_SHELL,
            displayNameRes = R.string.ai_tool_build_apk_name,
            descriptionRes = R.string.ai_tool_build_apk_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
            statusText = "正在编译 APK…",
            presentation = ToolPresentation(
                presentArgKeys = listOf("projectPath", "variant"),
                callStyle = CallStyle.COMMAND,
                resultStyle = ResultStyle.FIRST_LINE,
                outputStyle = OutputStyle.SHELL_OUTPUT,
            ),
            schema = toolSchema(
                name = TOOL_BUILD,
                description = "在本机的 Android APK 编译工具链（aapt + javac + D8 + apksigner）里构建一个" +
                    " Android 应用的 APK。需要先在「设置 → 本机执行环境」里装好 APK 编译工具链组件。" +
                    "项目代码应该在容器可访问的路径上（优先 /mnt/lab/<项目名>/，这样手机文件管理器里也能看到）。" +
                    "构建完成后如果 pushToGlasses=true，会自动通过 CXR-L 推送到眼镜端安装。" +
                    "⚠️ 首次为眼镜构建 APK 前先调 load_skill(name=\"glasses-apk\")：编译铁律、眼镜 UI 规格、" +
                    "LabToolClient 契约与常见报错对照都在该技能里；构建失败请读返回日志尾部再改代码。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "projectPath" to mapOf(
                            "type" to "string",
                            "description" to "项目根目录（容器内路径），例如 /mnt/lab/weather-app。目录里必须有 AndroidManifest.xml 与 src/（Java 源码）",
                        ),
                        "variant" to mapOf(
                            "type" to "string",
                            "enum" to listOf("debug", "release"),
                            "description" to "构建变体：debug（默认，保留调试信息）或 release（关调试信息、dex 优化）",
                        ),
                        "pushToGlasses" to mapOf(
                            "type" to "boolean",
                            "description" to "构建成功后是否自动推送到眼镜端安装（默认 false）。推眼镜需要眼镜在线并已连接 CXR-L",
                        ),
                    ),
                    "required" to listOf("projectPath"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        check(name == TOOL_BUILD) { "未知工具：$name" }

        // 前置检查
        if (!ProotInstaller.isInstalled(context)) {
            return "❌ 本机 Linux 环境未安装。请先去「设置 → 本机执行环境」安装 Linux 环境。"
        }
        if (!ApkToolchain.isInstalled(context)) {
            return "❌ APK 编译工具链未就绪。请先去「设置 → 本机执行环境」安装「APK 编译工具链」组件。"
        }

        val projectPath = args.optString("projectPath").trim()
        if (projectPath.isBlank()) {
            return "❌ 必须提供 projectPath（容器内的项目根目录）。"
        }
        val variant = args.optString("variant", "debug").ifBlank { "debug" }
        if (variant !in listOf("debug", "release")) {
            return "❌ variant 必须是 debug 或 release，当前值：$variant"
        }
        val pushToGlasses = args.optBoolean("pushToGlasses", false)

        // 检查项目目录存在 + 有 AndroidManifest.xml
        val dirCheck = ProotShell.runCommand(
            context,
            "test -d '$projectPath' && test -f '$projectPath/AndroidManifest.xml' && echo OK || echo MISSING",
            timeoutSec = 30L,
        )
        if (!dirCheck.ok || !dirCheck.stdout.trim().contains("OK")) {
            return "❌ 项目目录不可用：$projectPath。目录不存在或缺少 AndroidManifest.xml。" +
                "请先用 create_glasses_project 生成项目骨架，或确认项目代码已写入容器（通常是 /mnt/lab/<项目名>/）。"
        }

        // 执行编译流水线（流式日志进 Logcat）
        val result = ApkBuilder.build(
            context,
            projectPath,
            variant,
            onLog = { line -> Log.d(TAG, line) },
        )

        if (!result.ok) {
            return "❌ 构建失败（阶段：${result.stage}）：\n${result.output}\n\n" +
                "💡 常见原因：Java 源码有编译错误、AndroidManifest.xml 语法错误、缺少 android.jar（可重装工具链）。" +
                "可以用 run_shell 手动排查 $projectPath 下的源码。"
        }

        val apkInside = result.apkGuestPath
            ?: return "❌ 构建流程结束但没定位到产物 APK，请用 run_shell 检查 $projectPath/build/。"

        // 把 APK 从容器内导出到手机文件系统（/mnt/lab ↔ 下载/Lab）
        val exportName = "build-${System.currentTimeMillis()}.apk"
        val export = ProotShell.runCommand(
            context,
            "cp '$apkInside' '/mnt/lab/$exportName' && echo '/mnt/lab/$exportName'",
            timeoutSec = 60L,
        )
        val hostPath = if (export.ok) {
            "📦 APK 已导出到：**下载/Lab/$exportName**"
        } else {
            "⚠️ 导出到手机存储失败：${export.stderrTail(3)}。APK 在容器内路径：$apkInside"
        }

        // 推眼镜（如果用户要求）
        val pushResult = if (pushToGlasses) pushToGlasses(context, apkInside, projectPath) else null

        val sizeInfo = ProotShell.runCommand(
            context, "ls -lh '$apkInside' | awk '{print \$5}'", timeoutSec = 10L,
        ).stdout.trim()

        return buildString {
            append("✅ **${variant.uppercase()} 构建成功**")
            if (sizeInfo.isNotBlank()) append(" · $sizeInfo")
            append("\n\n$hostPath")
            if (pushResult != null) append("\n\n$pushResult")
            append("\n\n**产物：** `$apkInside`")
        }
    }

    /**
     * 容器内 APK 路径 → 宿主机文件 → CXR-L 推眼镜安装。
     *
     * 走 CXR-L SDK 而不是 adb push install：CXR-L 是 WiFi/BT 链路、眼镜端原生支持，
     * 且已在项目里完整封装（[CxrLHiRokidSession.installApk]）。
     *
     * 流程：容器内 APK → cp 到 /mnt/lab → 宿主 File() 引用 → cxrL.installApk()。
     */
    private fun pushToGlasses(context: Context, apkInside: String, projectPath: String): String {
        return try {
            // 1. 容器内 cp 到 /mnt/lab（宿主公共目录）
            val tempName = "glasses-install-${System.currentTimeMillis()}.apk"
            val cp = ProotShell.runCommand(
                context,
                "cp '$apkInside' '/mnt/lab/$tempName' && echo OK",
                timeoutSec = 60L,
            )
            if (!cp.ok) return "⚠️ 推眼镜失败：容器内 cp 失败（${cp.stderrTail(3)}）"

            // 2. 宿主侧找到这个文件（/mnt/lab 映射到 Download/Lab）
            val hostApk = java.io.File(
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                "Lab/$tempName",
            )
            if (!hostApk.exists()) return "⚠️ 推眼镜失败：APK 已导出但宿主找不到 ${hostApk.absolutePath}"

            // 2.5 真实包名：从项目 AndroidManifest.xml 读，显式传给安装接口。
            //     CXR-L 的 false 回执复核要靠它（SDK 误报 false 时用 adb 核对眼镜端 versionCode）；
            //     若交给 installApk(apkFile) 内部去猜，getPackageArchiveInfo 返回 null 时会兜底成
            //     文件名（如 build-1797058725014），复核必然失败 → 假失败。
            val pkgName = ProotShell.runCommand(
                context,
                "grep -o 'package=\"[^\"]*\"' '$projectPath/AndroidManifest.xml' | head -1 | sed 's/package=\"//;s/\"//'",
                timeoutSec = 10L,
            ).stdout.trim().ifBlank { null }

            // 3. 走 CXR-L 推眼镜
            val app = context.applicationContext as com.rokidlab.phone.app.LabApplication
            if (!app.hasCxrL()) {
                return "⚠️ 推眼镜跳过：CXR-L 会话尚未建立。APK 已在下载/Lab/$tempName。"
            }
            val cxrL = app.cxrL

            if (!cxrL.glassesReady) {
                return "⚠️ 推眼镜跳过：眼镜未连接。APK 已在下载/Lab/$tempName，眼镜上线后可手动推。"
            }

            var installed = false
            val latch = java.util.concurrent.CountDownLatch(1)
            val onResult: (Boolean) -> Unit = { ok ->
                installed = ok
                latch.countDown()
            }
            if (pkgName != null) cxrL.installApk(hostApk, pkgName, onResult)
            else cxrL.installApk(hostApk, onResult)
            val completed = latch.await(120, java.util.concurrent.TimeUnit.SECONDS)

            if (!completed) return "⏳ 推眼镜超时（2 min）。APK 在下载/Lab/$tempName。"
            if (installed) {
                "🎯 **已推送到眼镜并安装成功！**"
            } else {
                // SDK 回 false 不直接采信：眼镜端 SilentInstaller 会把 STATUS_SUCCESS(1) 误报成
                // Sys_Apk_Install_Failed（已知 SDK/系统 bug），包其实已落地。用 adbd 独立复核一次，
                // 把真实结果告诉模型，避免 AI 误以为失败而重复推送 / 去改本来没问题的代码。
                val expectedVc = runCatching {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageArchiveInfo(hostApk.absolutePath, 0)
                        ?.longVersionCode ?: -1L
                }.getOrDefault(-1L)
                val verified = if (pkgName != null && expectedVc > 0) {
                    cxrL.verifyGlassesApkVersion(pkgName, expectedVc)
                } else {
                    null
                }
                when (verified) {
                    true -> "🎯 **已推送到眼镜并安装成功！**（CXR-L 回报失败属眼镜端 SilentInstaller 误报，" +
                        "adb 复核确认 $pkgName 已在眼镜上，可直接启动）"
                    false -> "⚠️ 推眼镜失败：CXR-L 返回 false，adb 复核确认 $pkgName 未安装。" +
                        "APK 在下载/Lab/$tempName，重试前先确认眼镜在线。"
                    null -> "⚠️ 推眼镜结果不确定：CXR-L 返回 false，adb 复核不可用。" +
                        "APK 在下载/Lab/$tempName，可在眼镜上手动确认是否已出现该应用。"
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "推眼镜异常", e)
            "⚠️ 推眼镜异常：${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
