package com.rokidlab.phone.ai.tools

import android.content.Context
import android.util.Log
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.CallStyle
import com.rokidlab.phone.ai.OutputStyle
import com.rokidlab.phone.ai.ResultStyle
import com.rokidlab.phone.ai.ToolContentTrust
import com.rokidlab.phone.ai.ToolPresentation
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.ToolRisk
import com.rokidlab.phone.platform.ApkToolchain
import com.rokidlab.phone.platform.ProotInstaller
import com.rokidlab.phone.platform.ProotShell
import org.json.JSONObject

/**
 * 一键初始化 Rokid 眼镜端 Android 项目（Java 源码 + 原生工具链）。
 *
 * ## 为什么不再 `mkapk init`
 * mkapk 在 Ubuntu proot 里跑不起来（Termux 专用二进制，见 [ApkToolchain] 的类注释）。
 * 现在项目骨架由本工具**直接生成**：三个文件 + 目录结构，不依赖任何外部脚手架命令，
 * 生成的源码一律用 **Java**（rootfs 里的 kotlinc 是 1.3.31，太旧）。
 *
 * ## 生成的结构
 * ```
 * /mnt/lab/<项目名>/
 *   AndroidManifest.xml          # 包名、uses-sdk、全屏 Activity
 *   src/<包路径>/MainActivity.java
 *   res/values/strings.xml
 * ```
 * 之后 AI 只需要改源码 → build_apk → 推眼镜。
 */
internal object CreateGlassesProjectToolProvider : ToolProvider {

    private const val TAG = "CreateGlassesProject"

    const val TOOL_CREATE = "create_glasses_project"

    override val toolNames = setOf(TOOL_CREATE)

    override fun tools(): List<ToolEntry> = listOf(
        ToolEntry(
            name = TOOL_CREATE,
            group = ToolRegistry.DOMAIN_SHELL,
            displayNameRes = R.string.ai_tool_create_glasses_project_name,
            descriptionRes = R.string.ai_tool_create_glasses_project_desc,
            risk = ToolRisk.LOCAL_SIDE_EFFECT,
            sideEffect = true,
            contentTrust = ToolContentTrust.UNTRUSTED_EXTERNAL,
            statusText = "正在创建眼镜端项目…",
            presentation = ToolPresentation(
                presentArgKeys = listOf("projectName", "packageName"),
                callStyle = CallStyle.COMMAND,
                resultStyle = ResultStyle.FIRST_LINE,
                outputStyle = OutputStyle.SHELL_OUTPUT,
            ),
            schema = toolSchema(
                name = TOOL_CREATE,
                description = "在 /mnt/lab/ 下创建一个可编译的 Rokid 眼镜端 Android 项目骨架（Java 源码），" +
                    "自动生成 AndroidManifest.xml + MainActivity.java + LabToolClient.java + strings.xml（全屏、眼镜规格）。" +
                    "创建完成后就可以直接调用 build_apk 编译。" +
                    "生成的 LabToolClient 通过**眼镜端 RokidLink 的 ContentProvider**（content://com.rokidlab.rokidlink.tool）" +
                    "调用 Lab 的 AI 工具（音乐/推显示/搜索等），无需 IP、无需蓝牙权限。" +
                    "⚠️ 动手前**必须先调用 load_skill(name=\"glasses-apk\")**：编译铁律（只能 Java / 只用 android.jar）、" +
                    "480×640 单绿屏 UI 规格、LabToolClient 契约（子线程 + 工具名校验）、常见编译错误对照都在该技能里。",
                parameters = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "projectName" to mapOf(
                            "type" to "string",
                            "description" to "项目目录名 / 应用名，例如 weather-app。会在 /mnt/lab/<projectName>/ 创建",
                        ),
                        "packageName" to mapOf(
                            "type" to "string",
                            "description" to "Android 包名，必须是有效的反向域名格式，例如 com.example.weather",
                        ),
                        "labBridgeUrl" to mapOf(
                            "type" to "string",
                            "description" to "已废弃，可忽略。APK 侧调 Lab 工具走眼镜端 RokidLink 的 ContentProvider，" +
                                "不再需要手机 IP / baseUrl（传了也不会注入模板）。",
                        ),
                    ),
                    "required" to listOf("projectName", "packageName"),
                ),
            ),
        ),
    )

    override fun execute(context: Context, name: String, args: JSONObject): String {
        check(name == TOOL_CREATE) { "未知工具：$name" }

        // 前置检查：项目生成本身不需要工具链，但后续必然要编译，先提示清楚
        if (!ProotInstaller.isInstalled(context)) {
            return "❌ 本机 Linux 环境未安装。请先去「设置 → 本机执行环境」安装 Linux 环境。"
        }

        val projectName = args.optString("projectName").trim().ifBlank { "my-glasses-app" }
        if (!PROJECT_NAME_REGEX.matches(projectName)) {
            return "❌ projectName 只能包含字母、数字、`.`、`-`、`_`，当前值：$projectName"
        }
        val packageName = args.optString("packageName").trim()
        if (!PACKAGE_REGEX.matches(packageName)) {
            return "❌ packageName 必须是有效的反向域名格式（至少两段），例如 com.example.weather。当前值：$packageName"
        }

        val projectPath = "/mnt/lab/$projectName"

        // 防重复：目录已存在且有 AndroidManifest.xml → 拒绝覆盖（防止 AI 误删已有源码）
        val exists = ProotShell.runCommand(
            context,
            "test -f '$projectPath/AndroidManifest.xml' && echo EXISTS || echo NEW",
            timeoutSec = 10L,
        )
        if (exists.ok && exists.stdout.trim() == "EXISTS") {
            return "⚠️ 项目目录已存在且有 AndroidManifest.xml：$projectPath。" +
                "为了保护已有源码，本工具不会覆盖。请换一个 projectName，或先手动删除旧目录。"
        }

        val pkgPath = packageName.replace('.', '/')
        val script = buildString {
            append("set -eu\n")
            append("mkdir -p '$projectPath/src/$pkgPath' '$projectPath/res/values'\n\n")

            append("cat > '$projectPath/AndroidManifest.xml' << 'RL_MANIFEST_EOF'\n")
            append(AndroidManifestTemplate(packageName))
            append("\nRL_MANIFEST_EOF\n\n")

            append("cat > '$projectPath/src/$pkgPath/MainActivity.java' << 'RL_ACTIVITY_EOF'\n")
            append(MainActivityTemplate(packageName, projectName))
            append("\nRL_ACTIVITY_EOF\n\n")

            append("cat > '$projectPath/src/$pkgPath/LabToolClient.java' << 'RL_BRIDGE_EOF'\n")
            append(LabToolClientTemplate(packageName))
            append("\nRL_BRIDGE_EOF\n\n")

            append("cat > '$projectPath/res/values/strings.xml' << 'RL_STRINGS_EOF'\n")
            append(StringsXmlTemplate(projectName))
            append("\nRL_STRINGS_EOF\n")
        }

        Log.i(TAG, "生成项目骨架：$projectPath（$packageName）")
        val write = ProotShell.runCommand(
            context,
            script,
            timeoutSec = 60L,
            onStdoutLine = { line -> Log.d(TAG, line) },
            onStderrLine = { line -> Log.w(TAG, line) },
        )
        if (!write.ok) {
            return "❌ 写入项目骨架失败：${write.stderrTail(4).ifBlank { write.summary() }}"
        }

        // 验证骨架生成了
        val check = ProotShell.runCommand(
            context,
            "test -f '$projectPath/AndroidManifest.xml' && " +
                "test -f '$projectPath/src/$pkgPath/MainActivity.java' && " +
                "test -f '$projectPath/src/$pkgPath/LabToolClient.java' && " +
                "test -f '$projectPath/res/values/strings.xml' && echo OK || echo MISSING",
            timeoutSec = 10L,
        )
        if (!check.ok || !check.stdout.trim().contains("OK")) {
            return "❌ 骨架文件不全。请手动用 run_shell 检查 $projectPath/ 目录。"
        }

        val tree = ProotShell.runCommand(
            context,
            "cd '$projectPath' && find . -type f | sort | head -20",
            timeoutSec = 10L,
        )

        val toolchainReady = ApkToolchain.isInstalled(context)

        return buildString {
            append("✅ **眼镜端项目已创建**")
            append("\n\n📁 项目路径：`$projectPath`")
            append("\n📦 包名：`$packageName`")
            append("\n☕ 源码语言：Java（rootfs 的 Kotlin 编译器过旧，Android 模板统一用 Java）")
            append("\n\n**项目结构：**\n```\n")
            append(tree.stdout.trim())
            append("\n```\n")
            append("\n**下一步：**")
            append("\n1. 用 `read_code_file` 看一下 `$projectPath/src/$pkgPath/MainActivity.java`")
            append("\n2. 用 `save_code_file` 或 `apply_patch` 修改源码")
            if (toolchainReady) {
                append("\n3. 用 `build_apk(projectPath=\"$projectPath\", pushToGlasses=true)` 编译并推眼镜")
            } else {
                append("\n3. 先到「设置 → 本机执行环境」安装「APK 编译工具链」，再用 `build_apk` 编译")
            }
        }
    }

    private val PACKAGE_REGEX = Regex("^[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z_][a-zA-Z0-9_]*)+$")

    /** 目录名只允许安全字符：它会进 shell 脚本与 APK 文件名 */
    private val PROJECT_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

    /**
     * Rokid Glasses 最小可运行 Activity（Java）—— "Hello Rokid Glasses" 全屏显示。
     * 用 FrameLayout + TextView，零依赖（连 appcompat 都不用），确保第一次就能编译通过。
     */
    private fun MainActivityTemplate(pkg: String, appName: String) = """
package $pkg

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * $appName —— Rokid Glasses 端主 Activity
 *
 * 纯 Android SDK，零外部依赖，确保首次就能编译通过。
 * 眼镜端窗口默认全屏（AndroidManifest 里已声明），这里只用一个 TextView 居中显示。
 */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        TextView textView = new TextView(this);
        textView.setText("Hello Rokid Glasses");
        textView.setTextColor(Color.WHITE);
        textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        textView.setGravity(Gravity.CENTER);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(textView);
        setContentView(root);
    }
}
""".trimStart()

    /**
     * AndroidManifest.xml —— Rokid Glasses 特化。
     * theme 设为 @android:style/Theme.Black.NoTitleBar.Fullscreen 保证全屏无边框。
     * 权限只留 INTERNET + ACCESS_NETWORK_STATE：调 Lab 工具不再走 WiFi/蓝牙直连，
     * 而是眼镜端 RokidLink 的 ContentProvider 转发（走 RokidLink 已建好的 LabLink 链路），
     * 因此**不需要**任何 BLUETOOTH 权限（旧模板要求 BLUETOOTH_CONNECT 运行时授权，已删）。
     * <p>
     * `<queries>` 里的 provider 是 Android 11+ 包可见性必需项：targetSdk ≥ 30 时
     * 不声明就看不到别的应用的 Provider，ContentResolver.query 会直接查不到。
     */
    private fun AndroidManifestTemplate(pkg: String) = """
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$pkg">

    <!-- 预加常用权限，按需可删 -->
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />

    <!-- Android 11+ 包可见性：不声明则查不到 RokidLink 的 Lab 工具 Provider -->
    <queries>
        <provider android:authorities="com.rokidlab.rokidlink.tool" />
    </queries>

    <!-- Rokid Glasses: 480x640 单绿色，smallestWidth 420 够了 -->
    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34" />

    <application
        android:allowBackup="false"
        android:label="@string/app_name"
        android:supportsRtl="true"
        android:theme="@android:style/Theme.Black.NoTitleBar.Fullscreen">

        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:configChanges="orientation|screenSize|keyboardHidden">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

    </application>
</manifest>
""".trimStart()

    private fun StringsXmlTemplate(appName: String) = """
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">$appName</string>
</resources>
""".trimStart()

    /**
     * LabToolClient.java —— 眼镜 APK 侧调 Lab 工具的客户端（纯 android.jar，零第三方依赖）。
     *
     * 链路：APK → **眼镜端 RokidLink 的 ContentProvider**（content://com.rokidlab.rokidlink.tool）
     *      → RokidLink 与手机 Lab 之间**既有的** LabLink 复用流 → 手机 ToolRegistry → 结果原路回。
     *
     * 为什么不再走 WiFi HTTP / APK 自建 RFCOMM：
     *   1. 眼镜没有 WiFi 网卡，跟手机唯一现成的链路就是 RokidLink 已建好的那条复用流；
     *   2. APK 自己连蓝牙要 BLUETOOTH_CONNECT 运行时授权 + 手工指定 UUID，既脆弱又多一道权限；
     *   3. Provider 由 RokidLink 常驻进程持有，APK 侧只要 ContentResolver 三行代码。
     *
     * 端点：
     *   /run?name=XXX&args=JSON → 一列 result
     *   /list                   → 一列 name，多行
     *
     * 所有方法同步阻塞（内部等手机端执行完），**必须在子线程调用**；
     * 失败一律以 "ERROR: ..." 字符串返回，不抛异常。
     * 编译链兼容：纯 android.jar，六阶段编译（aapt→javac→D8→add dex→zipalign→sign）直接过。
     */
    private fun LabToolClientTemplate(pkg: String) = """
package $pkg;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import java.util.ArrayList;

/**
 * 调 RokidLab（手机端）的 AI 工具。
 *
 * 链路：本 APK → 眼镜端 RokidLink 的 ContentProvider → LabLink 复用流 → 手机 Lab → 工具执行。
 * 因此**不需要** WiFi、IP、蓝牙权限，也不需要配任何服务器地址。
 *
 * 用法（在 Activity 里，务必放子线程）：
 * <pre>
 * LabToolClient lab = new LabToolClient(this);
 * if (lab.isLabAvailable()) {
 *     String r = lab.call("control_music", "{\"action\":\"play\",\"songName\":\"晴天\"}");
 * }
 * String[] names = lab.listTools();
 * </pre>
 */
public class LabToolClient {

    /** 眼镜端 RokidLink 的 Lab 工具 Provider（见 RokidLink LabToolProvider） */
    public static final String AUTHORITIES = "com.rokidlab.rokidlink.tool";

    /** /run 返回的结果列名 */
    public static final String COLUMN_RESULT = "result";
    /** /list 返回的工具名列名 */
    public static final String COLUMN_NAME = "name";

    private final Context context;

    /** @param ctx 任意 Context（内部转 applicationContext，防内存泄漏） */
    public LabToolClient(Context ctx) {
        this.context = (ctx == null) ? null : ctx.getApplicationContext();
    }

    /**
     * 同步调 Lab 的某个工具。**必须在子线程调用**（要等链路往返 + 手机端执行完）。
     *
     * @param tool     工具名（见 listTools()），例如 "control_music" / "show_image"
     * @param argsJson 工具参数 JSON 字符串，无参工具传 "{}" 或 ""
     * @return 工具结果文本；以 "ERROR:" 开头表示失败（链路未建 / 手机端没连上等）
     */
    public String call(String tool, String argsJson) {
        if (tool == null || tool.isEmpty()) return "ERROR: tool is empty";
        if (context == null) return "ERROR: no context";
        String args = (argsJson == null || argsJson.isEmpty()) ? "{}" : argsJson;
        Uri uri = Uri.parse("content://" + AUTHORITIES + "/run").buildUpon()
                .appendQueryParameter("name", tool)
                .appendQueryParameter("args", args)
                .build();
        Cursor c = null;
        try {
            c = context.getContentResolver().query(uri, null, null, null, null);
            if (c == null || !c.moveToFirst()) return "";
            int idx = c.getColumnIndex(COLUMN_RESULT);
            if (idx < 0) return "";
            String value = c.getString(idx);
            return (value == null) ? "" : value;
        } catch (Throwable e) {
            return "ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) { /* 关闭失败无补救 */ }
            }
        }
    }

    /**
     * 列出 Lab 当前可用的全部工具名。
     *
     * @return 工具名数组；null = Provider 不可达（RokidLink 没装/没跑，或包可见性被拦）
     */
    public String[] listTools() {
        if (context == null) return null;
        Uri uri = Uri.parse("content://" + AUTHORITIES + "/list");
        Cursor c = null;
        try {
            c = context.getContentResolver().query(uri, null, null, null, null);
            if (c == null) return null;
            int idx = c.getColumnIndex(COLUMN_NAME);
            if (idx < 0) return new String[0];
            ArrayList<String> names = new ArrayList<String>();
            while (c.moveToNext()) {
                String n = c.getString(idx);
                if (n != null && !n.isEmpty()) names.add(n);
            }
            return names.toArray(new String[names.size()]);
        } catch (Throwable e) {
            return null;
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) { /* 关闭失败无补救 */ }
            }
        }
    }

    /** Provider 是否可达（可达即认为 Lab 侧链路在） */
    public boolean isLabAvailable() {
        return listTools() != null;
    }
}
""".trimStart()
}
