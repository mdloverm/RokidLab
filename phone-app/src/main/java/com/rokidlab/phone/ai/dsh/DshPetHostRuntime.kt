package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.platform.ProotShell
import com.rokidlab.phone.platform.WebPreviewManager
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * dsh 桌宠**宿主端**（host half）运行时（2026-11-25，阶段 B）。
 *
 * ## 为什么需要它
 * dsh-pet 这类插件是「客户端 + 宿主端」两半：web 客户端（client.js）在 WebView 里画宠物，
 * 宿主端（`lib/standalone.js`，Node）在回环上提供 `/dsh-pet-7340/config` 等 HTTP 路由。
 * Lab 此前只跑客户端 ⇒ 客户端 fetch 相对路径拿不到配置 ⇒ 宠物画不出来。
 *
 * ## 关键事实（源码精读，2026-11-25）
 * - standalone **不需要 DSH 运行时**：它把宿主 apply 跑在伪 ctx 上，只顶层 import 两个
 *   Electron 依赖（`@electron/get`、`@electron-internal/extract-zip`），且这两个只在
 *   「桌面 Electron」路径调用；无 DISPLAY 的 proot 里走不到 ⇒ 用**本地 stub 包**满足 import 即可，
 *   省掉 npm install 的 3 分钟 + 19MB 下载。
 * - 路由前缀 `/dsh-pet-7340` 是插件写死的；端口由本类分配并注入 `PREVIEW_PORT`，
 *   standalone 用 `--port $PREVIEW_PORT` 绑定 127.0.0.1（容器与宿主共享网络栈）。
 *
 * ## 生命周期（与 McpStdioBridge 同款）
 * - [ensureStarted] 懒启动（每 skinId 一把锁 + 双重检查，杜绝并发双拉）；
 * - [stop] 换肤/关闭时按 id 停；[stopAll] 在 rootfs install/uninstall/snapshot/restore 四处调用；
 * - [sweepOrphans] 冷启动扫 `/proc` 清上一轮 App 被杀遗留的野进程（独立标记 [SCRIPT_MARKER]）。
 *
 * ## 安全边界
 * - server 只绑 127.0.0.1（standalone 自身行为），端口随机分配；
 * - 宿主端文件只从**已签名索引来源**下载的 tarball 提取，且只落 `/mnt/lab/dsh-host/<id>/`；
 * - 启动前校验必备文件在位、Node 已装；任一缺失给可读失败，不伪冒配置数据。
 */
internal object DshPetHostRuntime {

    private const val TAG = "DshPetHost"

    /** 独立脚本标记：与 rl-mcp- / rl-preview- 分开，孤儿清扫互不误杀 */
    internal const val SCRIPT_MARKER = "rl-dshost-"

    /** 宿主端文件在 /mnt/lab 下的根目录（guest 与宿主共享） */
    internal const val GUEST_ROOT = "/mnt/lab/dsh-host"

    /**
     * 宿主端私有副本目录（filesDir 下，2026-12-13）。
     *
     * 共享盘（`Download/Lab/dsh-host/<id>`）会被用户清理下载目录/迁移存储整个抹掉，
     * 而宿主端的唯一写入点是导入流程 ⇒ 抹掉后永不重建。导入时在这里留一份
     * 不含 webm 的小副本，[restoreFromCache] 在共享盘缺失时补回，
     * 用户无需重新下载整个插件包。
     */
    internal const val CACHE_DIR = "dsh_host_cache"

    /**
     * 读取当前宿主实例的访问令牌（2026-12-15）：standalone 对非 GET 请求（PUT 保存配置、
     * POST/DELETE 菜单项）强制 `x-dsh-pet-token`，令牌每次启动随机生成并落在宿主的
     * `~/.dsh/dsh-pet/standalone-runtime.json`。按端口校验防读到旧会话残留。
     */
    fun tokenByPort(ctx: Context, port: Int): String? = runCatching {
        val file = File(ProotShell.rootfsDir(ctx), "root/.dsh/dsh-pet/standalone-runtime.json")
        if (!file.isFile) return@runCatching null
        val o = org.json.JSONObject(file.readText())
        if (o.optInt("port") != port) return@runCatching null
        val token = o.optString("token")
        token.takeIf { Regex("^[A-Za-z0-9_-]{43}$").matches(it) }
    }.getOrNull()

    private const val HEALTH_WAIT_MS = 12_000L
    /** 健康轮询间隔：proot+Node 启动后 100ms 级发现就绪，缩短首帧等待（原 300ms）。 */
    private const val HEALTH_POLL_MS = 100L

    /** 宿主端必备文件（缺一不可，缺了不启动、不伪冒） */
    internal val REQUIRED_FILES = listOf(
        "lib/standalone.js",
        "package.json",
        "assets/config.jsonc",
    )

    private class Session(
        val skinId: String,
        val port: Int,
        val process: java.lang.Process,
        val scriptFile: File,
        val log: MutableList<String>,
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val startLocks = ConcurrentHashMap<String, Any>()
    /**
     * 正在启动中的皮肤（2026-12-14 看门狗修复）：首次 ensureStarted 要 1~5s（proot+Node），
     * 旧看门狗 3s 后看到 portOf 为 null 就误判「无响应，重启」，与启动锁竞争并白打一次日志。
     * 值为在途调用计数（同皮肤并发 ensureStarted 时逐个进出，避免先结束的线程把标记清掉）。
     */
    private val starting = ConcurrentHashMap<String, Int>()
    /** 取消代次：换肤/停止时递增，让在途的 doEnsureStarted 在健康轮询里及时放弃并收尸。 */
    private val stopGen = ConcurrentHashMap<String, Long>()
    private val stopEpoch = java.util.concurrent.atomic.AtomicLong(0)

    private fun currentGen(skinId: String): Long = stopGen[skinId] ?: 0L
    private fun cancelled(skinId: String, gen: Long, epoch: Long): Boolean =
        stopEpoch.get() != epoch || currentGen(skinId) != gen

    /**
     * 前置条件不满足的皮肤（2026-12-13）：值 = 本次失败的特征串。
     *
     * 这类失败**重试一万次也一样**（rootfs 没装 / Node 没装 / 宿主端文件缺失）。
     * 旧实现的看门狗每 7s 空转重试一次，真机上稳定刷日志、白烧 CPU，
     * 而用户看到的仍是原生回落宠物 —— 没有任何收益。记下来后同特征不再尝试；
     * 目录内容变了（重新导入 → mtime 变）或 rootfs 装卸（[stopAll]）才重来一次。
     */
    private val permanentFailures = ConcurrentHashMap<String, String>()

    /** 该皮肤的永久失败特征（null = 没有）。看门狗据此停掉无意义的重试。 */
    fun permanentFailure(skinId: String): String? = permanentFailures[skinId]

    /** 该皮肤的宿主端是否在跑（诊断/UI 用） */
    fun isRunning(skinId: String): Boolean = sessions.containsKey(skinId)

    /** 在跑的宿主端口（诊断/UI 用；无 = null） */
    fun portOf(skinId: String): Int? = sessions[skinId]?.port

    /**
     * 确保 [skinId] 的宿主端在跑，返回 127.0.0.1 上的端口。**阻塞**（含健康检查），须在 IO 线程调。
     *
     * 失败是**可读原因**（NotInstalled / 缺文件 / 端口耗尽 / 启动后立即退出 / 健康检查超时），
     * 调用方据此在 UI 上如实说明，而不是让 WebView 对着一个死端口假装能跑。
     */
    fun ensureStarted(ctx: Context, skinId: String): Result<Int> {
        sessions[skinId]?.let { return Result.success(it.port) }
        val lock = startLocks.computeIfAbsent(skinId) { Any() }
        starting.merge(skinId, 1, Int::plus)
        try {
            synchronized(lock) {
                sessions[skinId]?.let { return Result.success(it.port) }
                return doEnsureStarted(ctx, skinId, currentGen(skinId), stopEpoch.get())
            }
        } finally {
            starting.computeIfPresent(skinId) { _, v -> if (v <= 1) null else v - 1 }
        }
    }

    /** 该皮肤是否正在首次启动（看门狗据此跳过误判）。 */
    fun isStarting(skinId: String): Boolean = (starting[skinId] ?: 0) > 0

    private fun doEnsureStarted(ctx: Context, skinId: String, gen: Long, epoch: Long): Result<Int> {
        if (!ProotShell.rootfsReady(ctx)) {
            Log.w(TAG, "ensureStarted FAIL: rootfs 未就绪")
            return Result.failure(IllegalStateException("本机执行环境（Ubuntu 容器）尚未安装，无法启动桌宠宿主端。"))
        }
        if (!com.rokidlab.phone.platform.NodeAddon.isInstalled(ctx)) {
            Log.w(TAG, "ensureStarted FAIL: Node 未安装（version=${com.rokidlab.phone.platform.NodeAddon.installedVersion(ctx)}）")
            return Result.failure(IllegalStateException("Node 24 尚未安装，无法启动桌宠宿主端。请到设置页安装 Node。"))
        }
        val hostDir = File(ProotShell.shareStatus(ctx).hostPath, "dsh-host/$skinId")
        Log.i(TAG, "ensureStarted: hostDir=${hostDir.absolutePath} exists=${hostDir.exists()}")
        // 共享盘被清理过（用户清 Download / 迁移存储）→ 先从私有副本补回，不必重新导入
        if (!hostFilesReady(hostDir) && restoreFromCache(ctx, hostDir, skinId)) {
            permanentFailures.remove(skinId)
        }
        // 宿主端静态素材自愈（2026-12-16）：旧版导入只写了三件套 + webm，宿主端 assets 缺
        // logo/pic/sound/fonts/memes → /logo 404（配置页头像看不到）、点击音效/字体也 404。
        healHostAssets(ctx, hostDir, skinId)
        val missing = REQUIRED_FILES.filter { !File(hostDir, it).isFile }
        if (missing.isNotEmpty()) {
            // 同一份目录内容不重复尝试（重新导入会改变目录 mtime → 允许再试一次）
            val signature = "${hostDir.exists()}|${hostDir.lastModified()}|${missing.joinToString(",")}"
            if (permanentFailures[skinId] == signature) {
                return Result.failure(IllegalStateException(
                    "桌宠宿主端文件缺失（${missing.joinToString("、")}），未启动。",
                ))
            }
            permanentFailures[skinId] = signature
            Log.w(TAG, "ensureStarted FAIL: 缺文件 ${missing.joinToString(",")}（不再重试，重新导入后自动恢复）")
            return Result.failure(IllegalStateException(
                "桌宠宿主端文件缺失（${missing.joinToString("、")}），未启动。" +
                    "该插件可能是纯素材皮肤或旧版本导入的，请重新导入一次。",
            ))
        }
        val port = allocPort(skinId)
        if (port == null) {
            Log.w(TAG, "ensureStarted FAIL: 端口耗尽")
            return Result.failure(IllegalStateException("分配不到空闲回环端口，本次没有启动。"))
        }

        // 命令：把皮肤的 lib/assets/package.json **拷贝**到 /tmp/work，再把
        // /opt/dsh/node_modules/* 软链进 /tmp/work/node_modules。
        // 为什么是"拷贝 + /tmp"两连：
        // 1) /sdcard 是 FUSE 虚拟存储，proot 里 ln -s Permission denied → 软链走 rootfs
        // 2) Node ESM 模块解析用 **canonicalized path**（跟随 symlink 目标）：
        //    把 lib/ 做成 symlink → Node 看到的还是 /mnt/lab/... → 找 node_modules 找不到。
        //    必须 lib/standalone.js 是一个真实文件（不是 symlink），Node 才会从 /tmp 往下找 node_modules。
        val guestDir = "$GUEST_ROOT/$skinId"
        val workDir = "/tmp/pet-$skinId"
        val script = buildString {
            append("rm -rf $workDir && mkdir -p $workDir\n")
            append("cp -r ${ProotShell.shellQuote(guestDir + "/lib")} $workDir/lib\n")
            append("cp -r ${ProotShell.shellQuote(guestDir + "/assets")} $workDir/assets\n")
            // 手机端 Lab 默认「关闭体感倾斜重力」（只改本次 /tmp 运行副本，不动皮肤原文件）：
            // WebView 会向页面投递真实的 deviceorientation 事件，手持轻微倾斜（>2°）就会触发
            // tiltGravity 体感常驻飞行（宠物跟着重力到处飘）。关闭倾斜重力后只有主动摇一摇/拖拽
            // 才会飞。
            // 注意：**不在这里强制 fixedEnabled**——它只关掉随机链里的转向/移动抽取，
            // 不影响拖拽位置（2026-12-16 源码核对 dsh-pet@0.4.14：拖拽位置 customPos 是
            // React 内存态、不落任何持久化存储；位置记忆由 Lab 侧在 DshPetOverlay 用
            // POST /dsh-pet-N/position 指令回放，见 DshPetPosStore）。
            append("sed -i -E 's/(\"tiltGravity\"[[:space:]]*:[[:space:]]*)true/\\1false/' $workDir/assets/config.jsonc 2>/dev/null || true\n")
            append("cp ${ProotShell.shellQuote(guestDir + "/package.json")} $workDir/package.json\n")
            append("mkdir -p $workDir/node_modules\n")
            append("# 皮肤自带的 @electron 等 stub 包（glob * 故意不 shellQuote，让 bash 展开）\n")
            append("if [ -d ${ProotShell.shellQuote(guestDir + "/node_modules")} ]; then\n")
            append("  cp -rn " + guestDir + "/node_modules/* $workDir/node_modules/ 2>/dev/null || true\n")
            append("fi\n")
            append("# 再把 DSH 共享依赖软链进来（皮肤自带同名包优先跳过）\n")
            append("for pkg in /opt/dsh/node_modules/*; do\n")
            append("  name=$(basename \"\$pkg\")\n")
            append("  [ -e \"$workDir/node_modules/\$name\" ] || ln -sf \"\$pkg\" \"$workDir/node_modules/\$name\"\n")
            append("done\n")
            append("cd $workDir || exit 90\n")
            append("exec node lib/standalone.js --port \"\$PREVIEW_PORT\"\n")
        }
        val log = mutableListOf<String>()
        val resident = ProotShell.startResident(ctx, script, port, scriptMarker = SCRIPT_MARKER) { line ->
            synchronized(log) {
                log.add(line)
                while (log.size > 30) log.removeAt(0)
            }
            Log.i(TAG, "node[out] $line")
        }
        if (resident == null) {
            Log.w(TAG, "ensureStarted FAIL: startResident 返回 null (port=$port)")
            return Result.failure(IllegalStateException("桌宠宿主进程没能拉起（proot 环境异常）。"))
        }

        Thread {
            runCatching { resident.process.waitFor() }
            if (sessions.remove(skinId) != null) {
                Log.i(TAG, "宿主进程自行退出：$skinId")
                runCatching { resident.scriptFile.delete() }
            }
        }.apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + HEALTH_WAIT_MS
        var reachable = false
        while (System.currentTimeMillis() < deadline) {
            // 启动被换肤/停止取消：立即收尸，别让旧皮肤的 Node 进程在后台占着端口
            if (cancelled(skinId, gen, epoch)) {
                Log.i(TAG, "ensureStarted 已取消：$skinId（换肤/停止）")
                runCatching { resident.process.destroy() }
                runCatching { resident.scriptFile.delete() }
                return Result.failure(IllegalStateException("启动已取消（换肤/停止）。"))
            }
            if (!resident.process.isAlive) {
                resident.process.waitFor(2, TimeUnit.SECONDS)
                runCatching { resident.scriptFile.delete() }
                val tail = synchronized(log) { log.takeLast(8).joinToString("\n") }
                Log.w(TAG, "ensureStarted FAIL: 进程立即退出，日志：$tail")
                return Result.failure(IllegalStateException("宿主进程启动后立即退出。日志：\n$tail"))
            }
            if (portReachable(port)) {
                reachable = true
                break
            }
            Thread.sleep(HEALTH_POLL_MS)
        }
        if (!reachable) {
            Log.w(TAG, "ensureStarted FAIL: 健康检查超时 (port=$port)")
            // 直接清理本次进程（不走 stop()：这里不该递增取消代次，免得误伤下一次启动）
            runCatching { resident.process.destroy() }
            runCatching { resident.scriptFile.delete() }
            return Result.failure(IllegalStateException("宿主端口 $port 在 ${HEALTH_WAIT_MS / 1000}s 内未就绪，已停止。"))
        }
        if (cancelled(skinId, gen, epoch)) {
            Log.i(TAG, "ensureStarted 就绪时已取消：$skinId")
            runCatching { resident.process.destroy() }
            runCatching { resident.scriptFile.delete() }
            return Result.failure(IllegalStateException("启动已取消（换肤/停止）。"))
        }
        sessions[skinId] = Session(skinId, port, resident.process, resident.scriptFile, log)
        Log.i(TAG, "桌宠宿主已启动：$skinId -> 127.0.0.1:$port")
        return Result.success(port)
    }

    /** 停掉某皮肤的宿主端（SIGTERM → 宽限后 SIGKILL）；同时取消该皮肤在途的启动 */
    fun stop(ctx: Context, skinId: String) {
        stopGen.merge(skinId, 1L, Long::plus)
        sessions.remove(skinId)?.let(::stopSession)
    }

    /**
     * 探活 + 必要时重启（2026-11-26）：宿主是 proot 里的 Node，会自行崩溃
     * （真机实测 `double free or corruption (out)` → signal 6 退出）。崩溃后 sessions
     * 里可能残留旧条目，不能只看 [isRunning]，要真连一次端口。
     *
     * @return 可用端口；重启失败 = null
     */
    fun reviveIfDead(ctx: Context, skinId: String): Int? {
        val port = portOf(skinId)
        if (port != null && probe(port)) return port
        // 首次启动在途（proot+Node 要 4~5s）：portOf 还是 null 不能当「无响应」，
        // 否则看门狗会 stop() 掉正在启动的进程、与启动锁竞争白耗 1~2s。
        if (port == null && isStarting(skinId)) return null
        Log.w(TAG, "宿主端无响应，重启：$skinId（旧端口 $port）")
        stop(ctx, skinId)
        return ensureStarted(ctx, skinId).getOrNull()
    }

    /** 回环端口探活：能建立连接 = 进程还活着 */
    private fun probe(port: Int): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 300) }
        true
    }.getOrDefault(false)

    /** rootfs 安装/重装/卸载前的强制清场 */
    fun stopAll(reason: String) {
        // 执行环境可能就变了（rootfs 装卸 / 快照恢复）→ 永久失败记录作废，允许重试一次
        permanentFailures.clear()
        // 取消所有在途启动（epoch 递增 ⇒ 任何代次的启动都会在轮询里自行收尸）
        stopEpoch.incrementAndGet()
        if (sessions.isEmpty()) return
        Log.i(TAG, "stopAll：$reason（${sessions.size} 个宿主）")
        sessions.keys.toList().forEach { sessions.remove(it)?.let(::stopSession) }
    }

    private fun stopSession(s: Session) {
        runCatching {
            s.process.destroy()
            if (!s.process.waitFor(2_000L, TimeUnit.MILLISECONDS)) s.process.destroyForcibly()
        }.onFailure { Log.w(TAG, "停止宿主 ${s.skinId} 出错：${it.message}") }
        runCatching { s.scriptFile.delete() }
    }

    /** 冷启动清扫上一轮 App 被杀遗留的野宿主进程（独立 marker，幂等） */
    fun sweepOrphans() {
        runCatching {
            val tracked = sessions.keys.toSet()
            val ours = File("/proc").listFiles()
                ?.filter { it.name.matches(Regex("\\d+")) }
                ?.filter { f ->
                    runCatching {
                        val cmd = File(f, "cmdline").readBytes().toString(Charsets.UTF_8)
                        cmd.contains(SCRIPT_MARKER) && tracked.none { cmd.contains(it) }
                    }.getOrDefault(false)
                }
                ?.mapNotNull { it.name.toIntOrNull() }
                .orEmpty()
            if (ours.isEmpty()) return
            Log.w(TAG, "发现 ${ours.size} 个遗留桌宠宿主进程，清理中：$ours")
            ours.forEach { WebPreviewManager.killTree(it) }
        }.onFailure { Log.w(TAG, "sweepOrphans 失败：${it.message}") }
    }

    /** 该皮肤是否具备启动宿主的完整文件（纯函数化的路径检查，便于诊断） */
    fun hostFilesReady(hostDir: File): Boolean = REQUIRED_FILES.all { File(hostDir, it).isFile }

    /**
     * 从私有副本恢复宿主端（2026-12-13）。
     *
     * 只在共享盘三件套不齐时调用。副本里也带 Electron stub，所以恢复后即可直接启动。
     * 已存在且大小相同的文件跳过（幂等，避免每次进聊天页重写）。
     *
     * @return 恢复后三件套是否齐（false = 这台设备从没在"有副本"的版本里导入过，
     *         只能重新导入一次皮肤）
     */
    internal fun restoreFromCache(ctx: Context, hostDir: File, skinId: String): Boolean {
        val cache = File(File(ctx.filesDir, CACHE_DIR), skinId)
        if (!REQUIRED_FILES.all { File(cache, it).isFile }) return false
        return runCatching {
            cache.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(cache).invariantSeparatorsPath
                val target = File(hostDir, rel)
                if (target.isFile && target.length() == f.length()) return@forEach
                target.parentFile?.mkdirs()
                f.copyTo(target, overwrite = true)
            }
            val ok = hostFilesReady(hostDir)
            Log.i(TAG, "宿主端已从私有副本恢复：$skinId → ${hostDir.absolutePath} ok=$ok")
            ok
        }.getOrElse { t ->
            Log.w(TAG, "宿主端从副本恢复失败：$skinId → ${t.message}")
            false
        }
    }

    /**
     * 宿主端静态素材自愈（2026-12-16）：
     * 1) 私有副本里有 `assets/` 下素材（logo/pic/sound/fonts/memes/main-character）→ 把共享盘缺失或
     *    大小不同的文件补回；
     * 2) `assets/logo.png` 仍缺 → 用该皮肤已落盘的 idle 图回填（dsh-pet JS 皮肤的 idle 就是
     *    包内 logo.png；旧版导入只存了 idle/icon，宿主端没有 logo，靠这步让**已装皮肤**
     *    不必重新导入也能显示头像）。
     * 失败只记日志，不影响宿主启动。
     */
    private fun healHostAssets(ctx: Context, hostDir: File, skinId: String) {
        runCatching {
            var healed = 0
            val cacheAssets = File(File(File(ctx.filesDir, CACHE_DIR), skinId), "assets")
            if (cacheAssets.isDirectory) {
                cacheAssets.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(cacheAssets).invariantSeparatorsPath
                    if (rel == "webm" || rel.startsWith("webm/")) return@forEach
                    val target = File(File(hostDir, "assets"), rel)
                    if (target.isFile && target.length() == f.length()) return@forEach
                    target.parentFile?.mkdirs()
                    f.copyTo(target, overwrite = true)
                    healed++
                }
            }
            val logo = File(hostDir, "assets/logo.png")
            if (!logo.isFile || logo.length() <= 0L) {
                val skin = PetSkinStore.listAllImported(ctx).firstOrNull { it.id == skinId }
                val idle = skin?.idlePath?.takeIf { it.isNotBlank() }?.let { File(it) }
                if (idle != null && idle.isFile && idle.length() in 65..PetSkinStore.MAX_IMAGE_BYTES) {
                    logo.parentFile?.mkdirs()
                    idle.copyTo(logo, overwrite = true)
                    healed++
                    Log.i(TAG, "宿主端头像自愈：从皮肤 idle 回填 logo.png（$skinId）")
                }
            }
            if (healed > 0) Log.i(TAG, "宿主端素材自愈：$skinId 补齐 $healed 个文件")
        }.onFailure { Log.w(TAG, "宿主端素材自愈失败：$skinId → ${it.message}") }
    }

    /**
     * 端口分配：**优先按皮肤取稳定端口**（2026-11-26）。
     *
     * 旧版每次随机：宿主崩溃重启后端口变了，WebView 里的 fetch 基址还是旧的 →
     * 全部 Failed to fetch，用户看到的就是「点动作没反应」。稳定端口下重启后前端
     * 无需换基址、无需重载页面，点动作立刻恢复。
     * 稳定段 39000..39499（skinId 散列），被占则顺序试 8 个，再不行回落随机。
     */
    private fun allocPort(skinId: String): Int? {
        val base = 39_000 + (skinId.hashCode() and 0x1FF)
        for (i in 0 until 8) {
            val p = base + i
            val ok = runCatching {
                ServerSocket().use {
                    it.reuseAddress = true
                    it.bind(InetSocketAddress("127.0.0.1", p))
                    true
                }
            }.getOrDefault(false)
            if (ok) return p
        }
        return runCatching {
            ServerSocket().use { s ->
                s.bind(InetSocketAddress("127.0.0.1", 0))
                s.localPort
            }
        }.getOrNull()
    }

    private fun portReachable(port: Int): Boolean = runCatching {
        Socket().use { s -> s.connect(InetSocketAddress("127.0.0.1", port), 250); true }
    }.getOrDefault(false)
}
