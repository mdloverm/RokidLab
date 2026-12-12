package com.rokidlab.phone.platform

import android.content.Context
import android.util.Log

/**
 * APK 编译流水线 —— 用 Ubuntu 原生工具把 `/mnt/lab/<项目>` 编成可安装的 APK。
 *
 * ## 流水线（与 Gradle 做的事等价，只是手动串起来）
 * ```
 * aapt package -m -J gen          # 资源索引 → R.java
 * javac -source 8 -target 8       # src + R.java → class 文件
 * D8 (r8.jar)                     # class 文件 → classes.dex
 * aapt package -F                 # 资源 + manifest → 未签名 APK
 * aapt add classes.dex            # dex 塞进 APK
 * zipalign -f 4                   # 4 字节对齐（否则部分系统拒装）
 * apksigner sign                  # 调试签名（缺失自动 keytool 生成）
 * ```
 * 每步都是一次独立的 [ProotShell.runCommand]：失败时能精确指向是哪一步、哪一行输出，
 * 而不是一条几千行的大日志里翻。proot 启动开销 ~0.2 s，分 6 步完全可以接受。
 *
 * ## 项目结构约定（由 `create_glasses_project` 生成）
 * ```
 * <项目>/
 *   AndroidManifest.xml
 *   src/<包路径>/<Java 源码>
 *   res/values/strings.xml        # 可选
 * ```
 * 中间产物全部收在 `build/.tmp/`，成品放 `build/<项目名>-<variant>.apk`；
 * `build/` 是容器内路径 `/mnt/lab/<项目>/build`，宿主「下载/Lab」里直接可见。
 *
 * ## 为什么用 javac 而不是 Kotlin
 * rootfs 里的 kotlin 编译器是 1.3.31（2019 年），既编译不了现代语法，也不支持
 * Java 21 的 class 文件；而 javac 随 OpenJDK 21 现成可用。生成的模板源码一律用 Java，
 * 避免"AI 写出 Kotlin 语法但编译器不认"的坑。
 *
 * ## 已知取舍
 *  - 只支持源码级依赖：不解析 Gradle / Maven 依赖，第三方库需要把 jar 放进 `libs/`；
 *    `libs/` 下的 jar 会被顺手加进 javac 与 D8 的 classpath（没有则忽略）；
 *  - 不做资源混淆 / 代码混淆：`release` 仅表示 `--release` 模式（关调试信息），体积差异有限。
 */
object ApkBuilder {

    private const val TAG = "ApkBuilder"

    /** 容器内固定的编译期依赖（由 [ApkToolchain] 放好） */
    private const val ANDROID_JAR = "/opt/extras/apk/android.jar"
    private const val R8_JAR = "/opt/extras/apk/r8.jar"

    /** 分阶段超时：编译与 dex 是主要耗时项，给足余量 */
    private const val TIMEOUT_PREPARE = 60L
    private const val TIMEOUT_RES = 180L
    private const val TIMEOUT_JAVAC = 300L
    private const val TIMEOUT_DEX = 300L
    private const val TIMEOUT_PACK = 120L
    private const val TIMEOUT_SIGN = 180L

    /** 构建结果：[ok]=false 时 [stage] 指出失败阶段，[output] 是该阶段输出的末尾 */
    data class Result(
        val ok: Boolean,
        val apkGuestPath: String? = null,
        val stage: String? = null,
        val output: String = "",
    )

    /**
     * 编译一个项目。
     *
     * @param projectPath 容器内项目根目录，例如 `/mnt/lab/weather-app`
     * @param variant `debug` 或 `release`
     * @param onLog 逐行输出回调（调用方通常转 Logcat）
     */
    fun build(
        ctx: Context,
        projectPath: String,
        variant: String,
        onLog: (String) -> Unit = {},
    ): Result {
        val steps = listOf(
            Step("准备构建目录", TIMEOUT_PREPARE, prepareScript(projectPath)),
            Step("打包资源与 R.java", TIMEOUT_RES, resourcesScript(projectPath)),
            Step("编译 Java 源码", TIMEOUT_JAVAC, javacScript(projectPath)),
            Step("生成 DEX", TIMEOUT_DEX, dexScript(projectPath, variant)),
            Step("写入 DEX", TIMEOUT_PACK, packDexScript(projectPath)),
            Step("对齐与签名", TIMEOUT_SIGN, signScript(projectPath, variant)),
        )

        for (step in steps) {
            Log.i(TAG, "▶ ${step.name}")
            val r = ProotShell.runCommand(
                ctx,
                step.script,
                timeoutSec = step.timeoutSec,
                onStdoutLine = { line -> onLog(line); Log.d(TAG, line) },
                onStderrLine = { line -> onLog(line); Log.w(TAG, line) },
            )
            if (!r.ok) {
                val tail = (r.stdout + "\n" + r.stderr).lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                    .takeLast(8)
                    .joinToString("\n")
                    .ifBlank { r.summary() }
                Log.e(TAG, "构建失败于「${step.name}」（exit=${r.code}）：$tail")
                return Result(ok = false, stage = step.name, output = tail)
            }
        }

        // 签名脚本最后一行输出 APK_PATH=<路径>
        val apkPath = ProotShell.runCommand(
            ctx,
            "ls -1t ${ProotShell.shellQuote(projectPath)}/build/*.apk 2>/dev/null | head -1\n",
            timeoutSec = 30L,
        ).stdout.trim()
        if (apkPath.isBlank()) {
            return Result(ok = false, stage = "定位产物", output = "构建流程结束但 build/ 下没有 APK")
        }
        return Result(ok = true, apkGuestPath = apkPath)
    }

    /** 一次流水线阶段：名字、超时、脚本 */
    private data class Step(val name: String, val timeoutSec: Long, val script: String)

    // ═══════════════════ 各阶段脚本 ═══════════════════

    /** 公共前缀：项目路径、产物目录、HOME（keytool 的 keystore 在 $HOME 下） */
    private fun script(projectPath: String, body: String): String = buildString {
        append("set -u\n")
        append("export HOME=/root\n")
        append("PD=${ProotShell.shellQuote(projectPath)}\n")
        append("BUILD=\"${'$'}PD/build\"\n")
        append("TMP=\"${'$'}BUILD/.tmp\"\n")
        append(body)
    }

    private fun prepareScript(projectPath: String): String = script(
        projectPath,
        """
        rm -rf "${'$'}TMP"
        mkdir -p "${'$'}TMP/gen" "${'$'}TMP/classes" "${'$'}TMP/dex"
        rm -f "${'$'}BUILD"/*.apk
        cd "${'$'}PD" || exit 90
        [ -f AndroidManifest.xml ] || { echo '× 缺少 AndroidManifest.xml'; exit 20; }
        [ -s $ANDROID_JAR ] || { echo '× 缺少 android.jar（请重新安装 APK 编译工具链）'; exit 21; }
        [ -s $R8_JAR ] || { echo '× 缺少 r8.jar（请重新安装 APK 编译工具链）'; exit 22; }
        echo '构建目录就绪'
        """.trimIndent() + "\n",
    )

    /**
     * 资源 + R.java。
     *
     * 优先 aapt（v1，一次调用同时产出 R.java 与资源包）；**aapt 不可用或失败**时退到
     * aapt2 两步式（compile → link）—— Ubuntu 的 aapt 是很老的 0.2 版，遇到新版
     * android.jar 的 resources.arsc 有可能解析失败，这条 fallback 是实测兜底。
     */
    private fun resourcesScript(projectPath: String): String = script(
        projectPath,
        """
        cd "${'$'}PD" || exit 90
        PACK_OK=false
        if command -v aapt >/dev/null 2>&1; then
          if [ -d res ]; then
            aapt package -f -m -J "${'$'}TMP/gen" -M AndroidManifest.xml -S res -I $ANDROID_JAR &&
              aapt package -f -M AndroidManifest.xml -S res -I $ANDROID_JAR -F "${'$'}TMP/unsigned.apk" &&
              PACK_OK=true
          else
            aapt package -f -m -J "${'$'}TMP/gen" -M AndroidManifest.xml -I $ANDROID_JAR &&
              aapt package -f -M AndroidManifest.xml -I $ANDROID_JAR -F "${'$'}TMP/unsigned.apk" &&
              PACK_OK=true
          fi
        fi

        if [ "${'$'}PACK_OK" != true ]; then
          echo '  aapt 不可用或打包失败，改用 aapt2'
          rm -rf "${'$'}TMP/gen" "${'$'}TMP/unsigned.apk"
          mkdir -p "${'$'}TMP/gen"
          AAPT2=$(command -v aapt2 || ls /usr/lib/android-sdk/build-tools/*/aapt2 2>/dev/null | sort -V | tail -1)
          [ -n "${'$'}AAPT2" ] || { echo '× 找不到 aapt / aapt2'; exit 25; }
          if [ -d res ]; then
            "${'$'}AAPT2" compile --dir res -o "${'$'}TMP/res.zip" || exit 26
            "${'$'}AAPT2" link -I $ANDROID_JAR --manifest AndroidManifest.xml --java "${'$'}TMP/gen" -o "${'$'}TMP/unsigned.apk" "${'$'}TMP/res.zip" || exit 27
          else
            "${'$'}AAPT2" link -I $ANDROID_JAR --manifest AndroidManifest.xml --java "${'$'}TMP/gen" -o "${'$'}TMP/unsigned.apk" || exit 27
          fi
        fi
        echo '资源与 R.java 就绪'
        """.trimIndent() + "\n",
    )

    /**
     * javac 编译 src + 生成的 R.java。
     *
     * ⚠️ 不用 `-bootclasspath android.jar`：JDK 9+ 已不接受该组合。改用 `-classpath` 把
     * android.jar 放进类路径，平台类仍来自 JDK —— 对"只用 Android API 的普通应用"没问题。
     * `-source 8 -target 8` 让 D8 收得下（class 版本 52），JDK 21 仍支持这两个值。
     * `libs/` 下的 jar 若存在则一起进 classpath（第三方依赖的唯一入口）。
     */
    private fun javacScript(projectPath: String): String = script(
        projectPath,
        """
        TMP_LIBS=""
        if [ -d "${'$'}PD/libs" ]; then
          for j in "${'$'}PD"/libs/*.jar; do
            [ -f "${'$'}j" ] && TMP_LIBS="${'$'}TMP_LIBS:${'$'}j"
          done
        fi
        find "${'$'}PD/src" "${'$'}TMP/gen" -name '*.java' 2>/dev/null > "${'$'}TMP/sources.txt"
        [ -s "${'$'}TMP/sources.txt" ] || { echo '× 没有找到 Java 源码（src/**.java）'; exit 30; }
        javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
          -classpath "$ANDROID_JAR${'$'}TMP_LIBS" \
          -d "${'$'}TMP/classes" @"${'$'}TMP/sources.txt" || exit 31
        echo 'Java 编译完成'
        """.trimIndent() + "\n",
    )

    /** D8：class → classes.dex（release 加 `--release` 关调试信息） */
    private fun dexScript(projectPath: String, variant: String): String {
        val mode = if (variant == "release") "--release" else "--debug"
        return script(
            projectPath,
            """
            CLASSES=$(find "${'$'}TMP/classes" -name '*.class' 2>/dev/null)
            [ -n "${'$'}CLASSES" ] || { echo '× 没有 class 产物'; exit 40; }
            LIB_CP=""
            if [ -d "${'$'}PD/libs" ]; then
              for j in "${'$'}PD"/libs/*.jar; do [ -f "${'$'}j" ] && LIB_CP="${'$'}LIB_CP:${'$'}j"; done
            fi
            if [ -n "${'$'}LIB_CP" ]; then CP_ARG="--classpath ${'$'}LIB_CP"; else CP_ARG=""; fi
            java -cp $R8_JAR com.android.tools.r8.D8 $mode --min-api 28 --lib $ANDROID_JAR ${'$'}CP_ARG --output "${'$'}TMP/dex" ${'$'}CLASSES || exit 41
            [ -f "${'$'}TMP/dex/classes.dex" ] || { echo '× d8 未生成 classes.dex'; exit 42; }
            echo 'DEX 生成完成'
            """.trimIndent() + "\n",
        )
    }

    /** 把 dex 塞进资源包（aapt add；没有 aapt 时用 zip） */
    private fun packDexScript(projectPath: String): String = script(
        projectPath,
        """
        cd "${'$'}TMP/dex" || exit 90
        if command -v aapt >/dev/null 2>&1; then
          aapt add "${'$'}TMP/unsigned.apk" classes.dex || exit 50
          if [ -f classes2.dex ]; then aapt add "${'$'}TMP/unsigned.apk" classes2.dex || exit 51; fi
        else
          command -v zip >/dev/null 2>&1 || { echo '× 缺少 aapt / zip，无法把 dex 放进 APK'; exit 52; }
          zip -q -j "${'$'}TMP/unsigned.apk" classes.dex || exit 50
        fi
        echo 'DEX 已写入 APK'
        """.trimIndent() + "\n",
    )

    /** zipalign + apksigner（调试签名缺失时自动 keytool 生成） */
    private fun signScript(projectPath: String, variant: String): String = script(
        projectPath,
        """
        ZL=$(command -v zipalign || ls /usr/lib/android-sdk/build-tools/*/zipalign 2>/dev/null | sort -V | tail -1)
        [ -n "${'$'}ZL" ] || { echo '× 找不到 zipalign'; exit 60; }
        "${'$'}ZL" -f 4 "${'$'}TMP/unsigned.apk" "${'$'}TMP/aligned.apk" || exit 61

        APKSIGNER=$(command -v apksigner || ls /usr/lib/android-sdk/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)
        [ -n "${'$'}APKSIGNER" ] || { echo '× 找不到 apksigner'; exit 62; }

        KS="${'$'}HOME/.android/debug.keystore"
        if [ ! -s "${'$'}KS" ]; then
          mkdir -p "${'$'}HOME/.android"
          keytool -genkeypair -keystore "${'$'}KS" -storepass android -keypass android \
            -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
            -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1 || { echo '× 生成调试签名失败（keytool）'; exit 63; }
        fi

        NAME=$(basename "${'$'}PD" | tr -cd 'A-Za-z0-9._-')
        [ -n "${'$'}NAME" ] || NAME=app
        OUT="${'$'}BUILD/${'$'}NAME-$variant.apk"
        "${'$'}APKSIGNER" sign --ks "${'$'}KS" --ks-pass pass:android --key-pass pass:android \
          --ks-key-alias androiddebugkey --out "${'$'}OUT" "${'$'}TMP/aligned.apk" || exit 64
        "${'$'}APKSIGNER" verify "${'$'}OUT" >/dev/null 2>&1 || { echo '× 签名校验失败'; exit 65; }
        echo "APK_PATH=${'$'}OUT"
        """.trimIndent() + "\n",
    )
}
