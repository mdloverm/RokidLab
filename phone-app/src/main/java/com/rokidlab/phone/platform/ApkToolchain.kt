package com.rokidlab.phone.platform

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * APK 编译工具链（aapt / zipalign / apksigner / javac / keytool + r8.jar + android.jar）的
 * **安装 → 校验**流程。
 *
 * ## 为什么不再用 mkapk（2026-12-11 决策）
 * mkapk 是 **Termux 专用包**：deb payload 装进 `/data/data/com.termux/files/usr/...`，
 * postinst 的 shebang 是 Termux bash，二进制依赖 bionic linker + Termux 版 libjvm.so。
 * 在本项目的 Ubuntu proot rootfs 里它**永远跑不起来**（已真机实测），而且半装状态还会
 * 把 dpkg 依赖树弄坏（`E: Unmet dependencies`），后续 apt 全部受影响。
 *
 * 所以改为**只用 Ubuntu 源里现成的标准工具**拼流水线（见 [ApkBuilder]）：
 *  - apt：`aapt`（资源/R.java）、`zipalign`（对齐）、`openjdk-21-jdk-headless`（javac / keytool / java）；
 *  - 从 deb 里只解出 `apksigner.jar` + `apksig.jar`（不装包，避免 default-jre → gtk → dbus 的桌面依赖链）；
 *  - 下载：`r8.jar`（提供 D8 dex 编译器）、`android.jar`（platform API 34 编译期依赖）。
 *
 * ## 为什么先清理 dpkg
 * mkapk 的 `dpkg --remove --force-all` 之后仍会留下未配置的依赖（openjdk-21-jre /
 * default-jre / apksigner），而且会写坏 dpkg 数据库（statoverride-new 残留 +
 * diversions-old 变成字符设备），使 `dpkg-statoverride` 报 EPERM、整条依赖链卡住。
 * 安装第一步就清掉这些残留并做 `dpkg --configure -a` + `apt-get -f install` 收尾，
 * 同时清掉实验期解到 rootfs 里的 `/data/data/com.termux` —— 用户不必手动救砖。
 *
 * ## 文件放在哪
 *  - 工具二进制：apt 装进 rootfs（与 Java / Git 同一条 apt 路径）；
 *  - `r8.jar` / `android.jar` / `apksigner.jar` + `apksig.jar`：放 **rootfs 之外的**
 *    `files/proot/extras/apk/`（见 [ProotShell.extrasDir]），重装 rootfs 不丢；
 *  - 调试签名：guest `$HOME/.android/debug.keystore`（丢了会自动重新生成）。
 *
 * ## 幂等与可重试
 * apt 天生幂等；r8.jar / android.jar 已存在且是合法 zip（首两字节 `PK`）就跳过下载；
 * 最终用 `D8 --version` 等命令做**可用性**校验，而不是只看文件在不在。
 */
object ApkToolchain {

    private const val TAG = "ApkToolchain"

    /** extras 下的子目录（guest 里是 `/opt/extras/apk`） */
    private const val DIR_NAME = "apk"

    /** r8.jar 的版本 —— 阿里云 / Google Maven 上确认存在的发布版本 */
    private const val R8_VERSION = "8.5.35"

    /**
     * r8.jar 下载源：阿里云镜像优先（国内直连快），Google Maven 殿后
     * （`dl.google.com` 在国内实测可达，与 `maven.google.com` 不同）。
     */
    private val R8_URLS = listOf(
        "https://maven.aliyun.com/repository/google/com/android/tools/r8/$R8_VERSION/r8-$R8_VERSION.jar",
        "https://dl.google.com/dl/android/maven2/com/android/tools/r8/$R8_VERSION/r8-$R8_VERSION.jar",
    )

    /**
     * platform zip 候选（内含 `android-<版本>/android.jar`）。
     * ⚠️ Google 仓库里 API 34 的**基础** platform 包不在 repository2-3.xml 的常规列表里，
     * `platform-34_r0x.zip` 全 404；实测可用的是 `platform-34-ext7_r03.zip`（63 MB）。
     * 后面的 33 / 35 只作为降级兜底：编译期 API 低一点不会影响基础应用的编译。
     */
    private val PLATFORM_ZIPS = listOf(
        "platform-34-ext7_r03.zip",
        "platform-33-ext5_r01.zip",
        "platform-35_r02.zip",
    )

    /** platform zip 镜像：Google 官方 + 腾讯云 AndroidSDK 镜像 */
    private val PLATFORM_BASES = listOf(
        "https://dl.google.com/android/repository",
        "https://mirrors.cloud.tencent.com/AndroidSDK",
    )

    /** 安装所需可用空间：android.jar 约 30 MB + zip 63 MB + r8 16 MB + apt 约 100 MB ⇒ 给 400 MB */
    private const val REQUIRED_FREE_BYTES = 400L * 1024 * 1024

    /** 整体超时：apt + 63 MB 下载，给 30 分钟（慢网也能装完） */
    private const val INSTALL_TIMEOUT_SEC = 1800L

    // ═══════════════════ 状态查询 ═══════════════════

    /** 工具链文件目录（宿主侧）；guest 里对应 `/opt/extras/apk` */
    fun apkDir(ctx: Context): File = File(ProotShell.extrasDir(ctx), DIR_NAME)

    /** r8.jar / android.jar 是否都已落盘（只做宿主侧快速判断，不启动 proot） */
    fun hasAssets(ctx: Context): Boolean {
        val dir = apkDir(ctx)
        // > 1 MB 的粗筛：防"下载到一半被杀"留下的半截文件被当成可用
        return File(dir, "r8.jar").length() > 1_000_000L &&
            File(dir, "android.jar").length() > 1_000_000L
    }

    /**
     * 是否已就绪：rootfs 里 aapt / zipalign / apksigner / javac / keytool 都在，
     * 且 D8 能真正跑起来、两个 jar 都已落盘。
     */
    fun isInstalled(ctx: Context): Boolean {
        if (!ProotInstaller.isInstalled(ctx)) return false
        if (!hasAssets(ctx)) return false
        return runCatching {
            val r = ProotShell.runCommand(
                ctx,
                """
                command -v aapt >/dev/null 2>&1 || exit 1
                command -v zipalign >/dev/null 2>&1 || exit 2
                apksigner version >/dev/null 2>&1 || exit 3
                command -v javac >/dev/null 2>&1 || exit 4
                command -v keytool >/dev/null 2>&1 || exit 5
                java -cp /opt/extras/apk/r8.jar com.android.tools.r8.D8 --version >/dev/null 2>&1 || exit 6
                echo READY
                """.trimIndent() + "\n",
                timeoutSec = 90L,
            )
            r.ok && r.stdout.contains("READY")
        }.getOrDefault(false)
    }

    // ═══════════════════ 安装 ═══════════════════

    /**
     * 安装 APK 编译工具链。**幂等**：已就绪时直接返回。
     *
     * 执行顺序：
     *  1. 预检 rootfs / 空间；
     *  2. 修复 mkapk 留下的 dpkg 半装状态 + 清理 Termux 残留；
     *  3. apt 装 aapt / zipalign / unzip（缺 javac 时补 OpenJDK 21）；
     *  4. 从 deb 里**只解出** apksigner.jar + apksig.jar（不装 apksigner 包，见下）；
     *  5. 多镜像下载 r8.jar；
     *  6. 准备 android.jar（优先复用系统 platform，否则下载 platform zip 解出）；
     *  7. 逐项校验工具可用性。
     *
     * ## 为什么 apksigner 不 apt install
     * Ubuntu 的 `apksigner` 硬依赖 `default-jre`，会连带拉进 **openjdk-21-jre → gtk-3 →
     * dconf → dbus → 一堆字体/图标主题**（真机实测多出 150 MB+ 的无用桌面件），
     * 而且这些包的 postinst 在 proot 里最容易失败（dbus 要 systemd、gtk 要 icon-cache 触发器）。
     * 我们只需要它的两个 jar（apksigner.jar 461 KB + apksig.jar 435 KB，纯 Java、headless JRE 就能跑），
     * 所以用 `apt-get download` + `dpkg-deb -x` 只取 jar，绕开整条桌面依赖链。
     * 这正是"新用户全新安装"与"老用户修完 mkapk"两条路径唯一的系统性差异点。
     *
     * 失败一律返回 [Capability.Unavailable]（不抛异常），原因可直接展示给用户。
     */
    suspend fun install(
        ctx: Context,
        onProgress: (ProotInstaller.Stage, Int) -> Unit = { _, _ -> },
        onLog: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Capability<Unit> = withContext(Dispatchers.IO) {
        onProgress(ProotInstaller.Stage.CHECK, -1)

        if (isInstalled(ctx)) {
            onProgress(ProotInstaller.Stage.DONE, 100)
            return@withContext Capability.Available(Unit)
        }
        if (!ProotInstaller.isInstalled(ctx)) {
            return@withContext Capability.Unavailable("请先安装 Linux 环境")
        }

        val free = ProotInstaller.freeBytes(ctx.filesDir)
        if (free in 0 until REQUIRED_FREE_BYTES) {
            return@withContext Capability.Unavailable(
                "存储空间不足：工具链安装约需 ${REQUIRED_FREE_BYTES / 1024 / 1024} MB，当前可用 ${free / 1024 / 1024} MB",
            )
        }
        if (free < 0) Log.w(TAG, "读不到可用空间，跳过预检继续安装")
        if (isCancelled()) return@withContext Capability.Unavailable("已取消")

        onProgress(ProotInstaller.Stage.DOWNLOAD, 0)
        val script = installScript()
        val result = ProotShell.runCommand(
            ctx,
            script,
            timeoutSec = INSTALL_TIMEOUT_SEC,
            onStdoutLine = { line ->
                onLog(line)
                Log.i(TAG, line)
            },
            onStderrLine = { line ->
                onLog(line)
                Log.w(TAG, line)
            },
        )

        if (isCancelled()) return@withContext Capability.Unavailable("已取消")

        onProgress(ProotInstaller.Stage.CONFIGURE, -1)
        if (!result.ok || !result.stdout.contains("TOOLCHAIN_OK")) {
            val trail = result.stdout.lineSequence()
                .filter { it.isNotBlank() }
                .toList()
                .takeLast(6)
                .joinToString(" / ")
                .ifBlank { result.stderrTail(4).ifBlank { result.summary() } }
            Log.e(TAG, "工具链安装失败（exit=${result.code}）：$trail")
            return@withContext Capability.Unavailable("APK 编译工具链安装失败：$trail")
        }

        if (!isInstalled(ctx)) {
            return@withContext Capability.Unavailable("安装脚本执行完成，但工具链自检未通过，请重试或查看日志")
        }

        onProgress(ProotInstaller.Stage.DONE, 100)
        Log.i(TAG, "APK 工具链就绪")
        Capability.Available(Unit)
    }

    /**
     * 编译工具链安装脚本。
     *
     * ⚠️ 脚本里 shell 变量的 `$` 必须写成 `${'$'}xxx` —— 直接写 `$xxx` 会被 Kotlin 当模板解析。
     */
    private fun installScript(): String = buildString {
        append("set -u\n")
        append("export DEBIAN_FRONTEND=noninteractive\n")
        append("export HOME=/root\n")
        append("mkdir -p /opt/extras/apk /root/.android\n\n")

        // ══════ 阶段 0：修复历史 mkapk 留下的 dpkg 状态 ══════
        // 真机实测（9fc033b0）：mkapk 半装把 dpkg 数据库写坏了 ——
        // /var/lib/dpkg/statoverride-new 残留 + diversions-old 变成字符设备，
        // 导致 dpkg-statoverride 报 EPERM（"error creating new backup file"），
        // dbus postinst 失败 → dconf → gtk → openjdk-21-jre → apksigner 整条链
        // 全部卡在 unconfigured，任何 apt 操作都以 Unmet dependencies 结束。
        // 清掉这两个残留文件并补一个空的 statoverride，dpkg --configure -a 即可自愈。
        append("echo '== 清理 dpkg 状态 =='\n")
        append("if dpkg -s mkapk >/dev/null 2>&1; then echo '  移除历史残留 mkapk'; dpkg --remove --force-all mkapk || true; fi\n")
        append("rm -rf /data/data/com.termux 2>/dev/null || true\n")
        append("rm -f /var/lib/dpkg/statoverride-new /var/lib/dpkg/diversions-old 2>/dev/null || true\n")
        append("[ -f /var/lib/dpkg/statoverride ] || touch /var/lib/dpkg/statoverride\n")
        append("dpkg --configure -a >/dev/null 2>&1 || echo '  dpkg 仍有未完成配置项，继续'\n")
        append("apt-get -f install -y >/dev/null 2>&1 || echo '  apt 依赖修复未完全成功，继续'\n\n")

        // ══════ 阶段 1：apt 工具链 ══════
        // ⚠️ 刻意**不装 apksigner 包**：它硬依赖 default-jre → openjdk-21-jre → gtk-3 →
        // dconf → dbus → 字体/图标主题（实测多 150 MB+），且这些 postinst 在 proot 里
        // 最容易翻车（dbus 要 systemd、gtk 要 icon-cache 触发器）。签名只需要它的两个 jar，
        // 阶段 2 用 apt-get download + dpkg-deb -x 单独取。
        append("echo '== 安装编译工具链（aapt / zipalign）=='\n")
        append("apt-get update -o Acquire::Retries=2 >/dev/null 2>&1 || echo '  apt 索引刷新失败，继续'\n")
        append("for pkg in ca-certificates curl unzip aapt zipalign; do\n")
        append("  apt-get install -y --no-install-recommends ${'$'}pkg >/dev/null 2>&1 || echo \"  跳过 ${'$'}pkg\"\n")
        append("done\n")
        // 工具在 PATH 里找不到时，从 build-tools 目录补软链（apksigner 是相对路径脚本，不软链）
        append("BTC=$(ls -d /usr/lib/android-sdk/build-tools/* 2>/dev/null | sort -V | tail -1)\n")
        append("for t in aapt aapt2 zipalign; do\n")
        append("  if ! command -v ${'$'}t >/dev/null 2>&1 && [ -n \"${'$'}BTC\" ] && [ -x \"${'$'}BTC/${'$'}t\" ]; then\n")
        append("    ln -sf \"${'$'}BTC/${'$'}t\" /usr/local/bin/${'$'}t\n")
        append("  fi\n")
        append("done\n")
        // javac / keytool 属于 JDK（JRE 里没有）；缺了就补装
        append("if ! command -v javac >/dev/null 2>&1 || ! command -v keytool >/dev/null 2>&1; then\n")
        append("  echo '== 安装 OpenJDK 21（javac / keytool）=='\n")
        append("  apt-get install -y --no-install-recommends openjdk-21-jdk-headless >/dev/null 2>&1 || echo '  OpenJDK 安装失败，继续'\n")
        append("fi\n\n")

        // ══════ 阶段 2：apksigner（只解 jar，不装包） ══════
        append("echo '== 准备 apksigner（只取 jar）=='\n")
        append("AD=/opt/extras/apk/apksigner\n")
        append("mkdir -p ${'$'}AD\n")
        append("if [ ! -s ${'$'}AD/apksigner.jar ] || [ ! -s ${'$'}AD/apksig.jar ]; then\n")
        append("  rm -rf /tmp/apksigner-deb\n")
        append("  mkdir -p /tmp/apksigner-deb/root\n")
        append("  cd /tmp/apksigner-deb || exit 13\n")
        append("  apt-get download apksigner libapksig-java >/dev/null 2>&1 || echo '  apt-get download 失败（稍后验证会报缺签名工具）'\n")
        // dpkg-deb -x 在这个 proot 里会失败（tar 无法 mkdir，真机实测 exit=2），
        // 改用 `dpkg-deb --fsys-tarfile | tar -xf -` 两步解包，验证可用。
        append("  for d in *.deb; do\n")
        append("    [ -f \"${'$'}d\" ] || continue\n")
        append("    dpkg-deb --fsys-tarfile \"${'$'}d\" 2>/dev/null | tar -xf - -C /tmp/apksigner-deb/root 2>/dev/null || echo \"  解包失败：${'$'}d\"\n")
        append("  done\n")
        append("  for f in /tmp/apksigner-deb/root/usr/share/java/apksigner*.jar; do [ -f \"${'$'}f\" ] && cp -L \"${'$'}f\" ${'$'}AD/apksigner.jar; done\n")
        append("  for f in /tmp/apksigner-deb/root/usr/share/java/apksig*.jar; do [ -f \"${'$'}f\" ] && cp -L \"${'$'}f\" ${'$'}AD/apksig.jar; done\n")
        append("  rm -rf /tmp/apksigner-deb\n")
        append("fi\n")
        append("if [ -s ${'$'}AD/apksigner.jar ] && [ -s ${'$'}AD/apksig.jar ]; then\n")
        append("  cat > /usr/local/bin/apksigner << 'RL_APKSIGNER_EOF'\n")
        append("#!/bin/sh\n")
        append("exec java -cp /opt/extras/apk/apksigner/apksigner.jar:/opt/extras/apk/apksigner/apksig.jar com.android.apksigner.ApkSignerTool \"${'$'}@\"\n")
        append("RL_APKSIGNER_EOF\n")
        append("  chmod +x /usr/local/bin/apksigner\n")
        append("  echo '  ✓ apksigner 就绪（jar 方式，无需 default-jre）'\n")
        append("else\n")
        append("  echo '  ⚠️ apksigner jar 未取到'\n")
        append("fi\n\n")

        // ══════ 阶段 3：r8.jar（提供 D8） ══════
        append("echo '== 准备 r8.jar（D8 dex 编译器）=='\n")
        append("R8=/opt/extras/apk/r8.jar\n")
        append("if [ ! -s ${'$'}R8 ] || [ \"$(head -c 2 ${'$'}R8 2>/dev/null)\" != \"PK\" ]; then\n")
        append("  rm -f ${'$'}R8 ${'$'}R8.part\n")
        append("  N=0\n")
        for (url in R8_URLS) {
            append("  N=$((N+1))\n")
            append("  echo \"  下载 r8 [${'$'}N/${R8_URLS.size}]：$url\"\n")
            append("  if curl -fL -sS --connect-timeout 20 --max-time 600 -o ${'$'}R8.part \"$url\" && [ -s ${'$'}R8.part ] && [ \"$(head -c 2 ${'$'}R8.part)\" = \"PK\" ]; then\n")
            append("    mv ${'$'}R8.part ${'$'}R8\n")
            append("    echo '  ✓ r8.jar 就绪'\n")
            append("    break\n")
            append("  fi\n")
            append("  rm -f ${'$'}R8.part\n")
        }
        append("fi\n")
        append("if [ ! -s ${'$'}R8 ]; then echo '× r8.jar 下载失败：所有镜像均不可用'; exit 4; fi\n\n")

        // ══════ 阶段 4：android.jar ══════
        append("echo '== 准备 android.jar（platform 编译依赖）=='\n")
        append("AJ=/opt/extras/apk/android.jar\n")
        append("if [ ! -s ${'$'}AJ ]; then\n")
        append("  SYS_JAR=$(ls /usr/lib/android-sdk/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)\n")
        append("  if [ -n \"${'$'}SYS_JAR\" ]; then cp \"${'$'}SYS_JAR\" ${'$'}AJ; echo \"  ✓ 复用系统 platform：${'$'}SYS_JAR\"; fi\n")
        append("fi\n")
        append("if [ ! -s ${'$'}AJ ]; then\n")
        append("  GOT=false\n")
        for (zip in PLATFORM_ZIPS) {
            for (base in PLATFORM_BASES) {
                append("  if [ \"${'$'}GOT\" = false ]; then\n")
                append("    echo '  下载 $base/$zip'\n")
                append("    if curl -fL -sS --connect-timeout 20 --max-time 1800 -o /tmp/platform.zip '$base/$zip' && [ -s /tmp/platform.zip ]; then\n")
                append("      if unzip -o -j /tmp/platform.zip '*/android.jar' -d /opt/extras/apk >/dev/null 2>&1 && [ -s ${'$'}AJ ]; then\n")
                append("        GOT=true\n")
                append("        echo '  ✓ android.jar 就绪'\n")
                append("      fi\n")
                append("    fi\n")
                append("    rm -f /tmp/platform.zip\n")
                append("  fi\n")
            }
        }
        append("fi\n")
        append("if [ ! -s ${'$'}AJ ]; then echo '× android.jar 准备失败：请检查网络后重试'; exit 5; fi\n\n")

        // ══════ 阶段 5：逐项校验 ══════
        append("echo '== 校验工具链 =='\n")
        append("command -v aapt >/dev/null 2>&1 || { echo '× aapt 不可用（apt 安装失败）'; exit 6; }\n")
        append("command -v zipalign >/dev/null 2>&1 || { echo '× zipalign 不可用'; exit 7; }\n")
        append("apksigner version >/dev/null 2>&1 || { echo '× apksigner 不可用（缺 jar 或 Java）'; exit 8; }\n")
        append("command -v javac >/dev/null 2>&1 || { echo '× javac 不可用（需要 JDK 而非 JRE）'; exit 9; }\n")
        append("command -v keytool >/dev/null 2>&1 || { echo '× keytool 不可用'; exit 10; }\n")
        append("java -cp ${'$'}R8 com.android.tools.r8.D8 --version >/dev/null 2>&1 || { echo '× D8 无法运行（r8.jar 损坏？）'; exit 11; }\n")
        append("echo 'TOOLCHAIN_OK'\n")
    }
}
