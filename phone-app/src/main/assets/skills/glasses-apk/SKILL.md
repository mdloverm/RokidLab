---
name: glasses-apk
description: 当用户要求把应用**打包成 APK 装到 Rokid 眼镜上**（做成独立 App、调用 Lab 的音乐/推显示/搜索能力、编译并推送 APK）时使用。命中词：眼镜 App、眼镜应用、打包 APK、装到眼镜、create_glasses_project、build_apk、调 Lab 工具、做个眼镜软件。⚠️ 排他：AIUI 智能体应用（.aix）用 aiui-dev；HUD 悬浮层/HUD 主题用 glass_hud + hud-design；本技能只负责原生 Android APK 工程。
---

# 眼镜端 APK 开发（glasses-apk）

> 适用范围：需要**装到眼镜上的独立 Android 应用**（有自己图标、自己进程、自己界面）。
> 与另两个技能的分工：AIUI（.aix 智能体，走 aiui-dev）/ HUD（glass_hud 悬浮层，走 hud-design）
> 都不产出 APK；反过来，**要 APK 就不要用 AIUI/HUD 那条链路**。

## 1. 标准工作流（三步，别跳）

```
create_glasses_project(projectName="weather-app", packageName="com.example.weather")
  → 改 /mnt/lab/weather-app/src/<包路径>/MainActivity.java（+ 需要时加类/资源）
  → build_apk(projectPath="/mnt/lab/weather-app", pushToGlasses=true)
```

- `create_glasses_project` 只**建骨架**（AndroidManifest.xml + MainActivity.java + LabToolClient.java + res/values/strings.xml）；
  目录已存在且有 Manifest 时**拒绝覆盖**，改代码请直接改文件，不要再调一次创建。
- 项目必须放 `/mnt/lab/<项目名>/`（容器内路径 = 手机文件管理器可见）。
- `labBridgeUrl` 参数**已废弃**，不要传（传了也不注入）。
- `build_apk` 失败时返回的是真实编译日志尾部，**先读最后 20 行再改代码**，不要盲改。

## 2. 编译铁律（违反了直接编译不过）

| 铁律 | 原因 |
|---|---|
| **源码只能是 Java** | 容器里的 kotlinc 是 1.3.31，现代 Kotlin 语法编不过 |
| **只能用 android.jar 自带 API** | javac 的 classpath 只有 android.jar |
| 禁止 androidx / support / appcompat / ConstraintLayout / RecyclerView / Compose | 没有依赖仓库，没有 aar |
| 禁止 OkHttp / Retrofit / Gson / Jackson / Kotlin 库 | 同上；JSON 用 `org.json.JSONObject`（SDK 自带） |
| 禁止 Java 9+ 语法：`var`、record、sealed、switch 表达式、文本块 | D8 只按 Java 8 处理 |
| 时间日期用 `java.text.SimpleDateFormat` + `java.util.Calendar` | `java.time.*` 在老工具链上不可靠 |
| 不写 build.gradle、不写依赖声明 | 编译链是 aapt → javac → D8 → aapt add dex → zipalign → apksigner，没有 Gradle |
| 资源引用必须存在 | `@string/xxx` 没定义就是 aapt 报错；先加到 `res/values/strings.xml` |
| 只支持 res/ 下 aapt 认识的资源（values、drawable、layout、mipmap） | 复杂资源处理没接 |

界面用**代码构建 View**（模板就是这么写的：`FrameLayout` + `TextView`），比 layout XML 少一层出错面。

## 3. 屏幕与交互规格（480×640 单绿）

- 分辨率 **480×640**，竖屏；`Theme.Black.NoTitleBar.Fullscreen` 已配好，别自己换主题。
- 视觉体系是**单色绿显示**：背景 `#000000`，主文字 `Color.WHITE` 或 `#7CFF9B`，强调色 `#00E676`。
  多色设计在眼镜上看不出区别，用**亮度/粗细/字号**分层，不要用彩虹配色。
- 字号：正文 ≥ 18sp，标题 26–32sp，一行别超过 ~12 个汉字（宽 480px 会挤）。
- 禁止多列网格、小图标、细线框、长段落滚动阅读。
- 交互：靠**触摸板 + 功能键**，输入不精确。主交互只做「大区域点击 + 少量滑动」；
  同时监听 `KEYCODE_DPAD_CENTER` / `KEYCODE_ENTER` 作为确认键。
- 眼镜会熄屏/亮屏：`onPause`/`onResume` 可能频繁发生，别在那里做重活或重置状态机。

## 4. 调 Lab 的 AI 工具（LabToolClient）

模板已生成 `LabToolClient.java`，链路是
`APK → 眼镜端 RokidLink 的 ContentProvider（content://com.rokidlab.rokidlink.tool）→ 已有 LabLink 复用流 → 手机 Lab ToolRegistry → 结果原路返回`。

**因此：不需要 WiFi、不需要 IP、不需要任何蓝牙权限、不需要先查 baseUrl。** 手机换网络也不影响。

```java
// ⚠️ 必须在子线程：call() 同步阻塞到手机端执行完，主线程调会 ANR
new Thread(new Runnable() {
    public void run() {
        LabToolClient lab = new LabToolClient(MainActivity.this);
        final boolean up = lab.isLabAvailable();
        final String r1 = lab.call("get_current_time", "{}");
        final String r2 = lab.call("control_music", "{\"action\":\"play\",\"songName\":\"晴天\"}");
        runOnUiThread(new Runnable() { public void run() { tv.setText(r1 + "\n" + r2); } });
    }
}, "lab-call").start();
```

契约（别改，改了就是错的）：

| 项 | 约定 |
|---|---|
| 构造 | `new LabToolClient(Context)`（内部转 applicationContext） |
| `isLabAvailable()` | `true` = Provider 可达（RokidLink 在跑且链路在） |
| `listTools()` | `String[]`；`null` = 不可达。**工具名只能从这里取，禁止臆造** |
| `call(tool, argsJson)` | `argsJson` 是**JSON 字符串**（不是 JSONObject）；无参传 `"{}"`（`""` 也当 `{}`） |
| 返回值 | 纯文本工具结果；`ERROR:` 开头 = 失败；不抛异常 |
| 常量 | `AUTHORITIES` / `COLUMN_RESULT` / `COLUMN_NAME` 不要改 |

常见工具：`control_music`（action=play/pause/next/prev + songName）、`show_image`、`push_screen`、
`web_search`、`get_weather`、`get_current_time`。调用前不确定参数就用 `listTools()` 拿名字，
需要参数细节时回到工具清单确认（schema 在手机端）。

失败语义与处置：

- `ERROR: IllegalArgument...not found` / `unknown tool` → 工具名写错，重新 `listTools()`。
- `ERROR: SecurityException...` / `listTools()` 返回 `null` → 眼镜端 RokidLink 没装/没运行，
  或 Manifest 少了包可见性声明（`<queries><provider android:authorities="com.rokidlab.rokidlink.tool"/></queries>`，模板已带，别删）。
- 空字符串 → Provider 返回空结果，检查手机端 Lab 是否在前台运行。

## 5. 常见错误对照表

| 现象 | 原因 / 修法 |
|---|---|
| `aapt: error: resource string/xxx not found` | 用了没定义的 `@string/`，先补 `res/values/strings.xml` |
| `error: cannot find symbol: class AppCompatActivity` | 用了 androidx，改回 `Activity` |
| `error: cannot find symbol: class OkHttpClient` | 用了第三方库，改 `HttpURLConnection` 或直接调 Lab 工具 |
| `D8: ... unsupported class file version` | 用了高版本 JDK 语法/库，降到 Java 8 写法 |
| 装上去点图标没反应 | Activity 缺 `LAUNCHER` intent-filter，或 targetSdk≥31 缺 `android:exported="true"` |
| 装不上（INSTALL_FAILED_OLDER_SDK） | `uses-sdk` 被改动；眼镜是 API 31，保持 minSdk 28 / targetSdk 34 |
| 界面一片黑，没文字 | 文字颜色与背景同色；单绿屏请用白/浅绿字配黑底 |
| 点了没反应 | 事件绑在了错误容器上；把 OnClickListener 设到大面积 View（如根 `FrameLayout`） |
| 文字被截断 | 一行太长；缩短文案或降字号到 18–20sp、允许两行 |

## 6. 交付前自检

1. 没有 import 任何 `androidx.*` / 第三方包（全文搜一遍）。
2. 所有用户可见文案：中文简体为主，需要英文就加 `res/values-en/strings.xml`；不在 Java 里散落硬编码长文案。
3. 调 Lab 工具的代码在子线程，结果回写用 `runOnUiThread`。
4. `build_apk(pushToGlasses=true)` 成功后，用 `run_shell` 跑
   `adb -s <眼镜序列号> logcat -s <你的 TAG>` 确认关键日志，再向用户报「已装到眼镜」。
5. 报结果时给用户：应用名、包名、桌面图标位置、怎么退出（返回键/功能键）。
