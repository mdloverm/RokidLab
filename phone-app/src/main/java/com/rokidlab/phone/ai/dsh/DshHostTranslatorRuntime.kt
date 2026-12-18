package com.rokidlab.phone.ai.dsh

import android.content.Context
import android.util.Log
import com.rokidlab.phone.platform.NodeAddon
import com.rokidlab.phone.platform.ProotShell
import com.rokidlab.phone.platform.WebPreviewManager
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DSH **宿主半插件**的翻译器运行时（P2 产品化第 1 步，2026-12-16；spike 口径见
 * `deliverables/cordis-bridge-comparison-2026-12-16.md` §5.2「L3 落地口径」）。
 *
 * ## 它是什么
 * DSH 宿主半插件是「Node + Cordis 服务模块」（`lib/index.js`：`inject` 依赖、`ctx.tools.register`、
 * `ctx.systemPrompt.section` …）。Lab 里的运行形态是：**proot 里常驻一个 Node 进程**，
 * 跑 `assets/dsh_translator/` 下的翻译器（最小 cordis 内核 + `ctx.*` 服务翻译 + `@deepseek-ai/` 系
 * 模块壳），翻译器开一个**只绑 127.0.0.1** 的 HTTP 服务供 Kotlin 调用——与桌宠宿主端
 * （[DshPetHostRuntime]）完全同款：回环共享网络栈，Kotlin 直连 `127.0.0.1:<port>`。
 *
 * ## 与桌宠宿主端的三处差别（都来自 spike 实测）
 *  1. **入口不是插件自己的 standalone**，而是 Lab 自带的翻译器：`node host-translator.mjs
 *     --workdir <工作副本> --port $PREVIEW_PORT --token <一次性令牌>`；翻译器再按
 *     `package.json → dsh.bundle.patch → cordis.patch.yml` 的挂载行去 `apply` 插件的 `lib/index.js`。
 *  2. **每次启动随机令牌**：除 `GET /health` 外所有端点都要 `x-dsh-host-token`
 *     （翻译器本身开给任意本地进程，令牌挡住「同机别的 App 调走工具」）。
 *  3. **工作副本仍拷到 `/tmp`**：`/mnt/lab` 是 FUSE，Node ESM 的模块解析走 canonicalized path
 *     ⇒ 直接跑共享盘上的脚本会找不到 `node_modules`（桌宠那次踩过的同一坑）。
 *
 * ## 生命周期（与 McpStdioBridge / DshPetHostRuntime 同款）
 *  - [ensureStarted] 懒启动（每 pluginId 一把锁 + 双重检查，杜绝并发双拉）；
 *  - 启动成功后读一次 `/state` 发布到 [DshHostToolRegistry]（工具接进 `ToolRegistry` 动态 provider、
 *    提示词段供 `AiTurnPreparation` 注入；P2 第 2 步 A，2026-12-17）；
 *  - [stop] 换插件/停用时按 id 停并撤下该插件贡献；[stopAll] 在 rootfs install/uninstall/snapshot/restore
 *    四处调用并清空注册表；翻译器进程自行退出时也会撤下贡献（不留"看起来可用"的死工具）；
 *  - [sweepOrphans] 冷启动扫 `/proc` 清上一轮 App 被杀遗留的野进程（独立标记 [SCRIPT_MARKER]，
 *    按**脚本文件名**认领在册进程——比只比插件 id 精确，不会误杀正在跑的会话）。
 *
 * ## 安全边界（报告 §9 硬约束 1「翻译 ≠ 放权」）
 *  - 插件目录只从共享盘 `Download/Lab/dsh-plugins/<id>`（安装器落盘处）拷进 `/tmp` 工作副本；
 *  - 翻译器只绑 127.0.0.1 + 随机端口 + 一次性令牌；**工具调用本身仍要过 Lab 的审批闸门**——
 *    这一层只负责「把宿主插件的工具跑起来」，不代替 `ToolGateway → ApprovalGate`；
 *  - `attachments` 等未翻译服务在翻译器里是**调用即抛**（防静默假成功），`inject` 含未翻译服务的
 *    插件行不 `apply`，状态 `skipped-missing-inject`（见 [DshHostTranslatorState.STATUS_SKIPPED_MISSING_INJECT]）。
 */
internal object DshHostTranslatorRuntime {

    private const val TAG = "DshHostTrans"

    /** 独立脚本标记：与 rl-mcp- / rl-preview- / rl-dshost- 分开，孤儿清扫互不误杀 */
    internal const val SCRIPT_MARKER = "rl-dshtrans-"

    /** 翻译器资产目录（随 APK 分发；唯一事实源，`scripts/dsh_host_spike/run_spike.mjs` 直接测它） */
    internal const val ASSET_DIR = "dsh_translator"

    private val TRANSLATOR_FILES = listOf("host-translator.mjs", "mini-yaml.mjs", "module-shells.mjs")

    /** 翻译器脚本落到 extras（宿主侧 `files/proot/extras/…`；guest 固定挂 `/opt/extras`） */
    private const val EXTRAS_REL = "dsh-translator"
    private const val GUEST_TRANSLATOR_DIR = "/opt/extras/dsh-translator"

    /** 宿主半插件安装目录：共享盘 `Download/Lab/dsh-plugins/<id>` ↔ guest `/mnt/lab/dsh-plugins/<id>` */
    internal const val SHARE_REL = "dsh-plugins"
    internal const val GUEST_PLUGIN_ROOT = "/mnt/lab/dsh-plugins"

    /** guest 内工作副本前缀（每次启动重建：`rm -rf` + 重拷，避免上一次的壳/配置残留） */
    private const val WORK_ROOT = "/tmp/dsht-"

    private const val HEALTH_WAIT_MS = 15_000L
    private const val HEALTH_POLL_MS = 150L
    private const val CONNECT_TIMEOUT_MS = 800
    private const val READ_TIMEOUT_MS = 5_000

    /** 工具执行可能较慢（插件自己发 HTTP/下载），单独放宽读超时 */
    private const val TOOL_READ_TIMEOUT_MS = 30_000

    /** 插件 id 只允许安全字符（会拼进 shell 脚本与路径 → 不能有空格/引号/`/`/`..`） */
    private val SAFE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    private class Session(
        val pluginId: String,
        val port: Int,
        val token: String,
        val process: java.lang.Process,
        val scriptFile: File,
        val log: MutableList<String>,
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val startLocks = ConcurrentHashMap<String, Any>()
    private val rng = SecureRandom()

    /** 该插件的翻译器进程是否在跑 */
    fun isRunning(pluginId: String): Boolean = sessions.containsKey(pluginId)

    /** 在跑的端口（无 = null） */
    fun portOf(pluginId: String): Int? = sessions[pluginId]?.port

    /** 共享盘上的插件目录（安装器落盘处；运行时从这里拷进 /tmp 工作副本） */
    fun pluginDir(ctx: Context, pluginId: String): File =
        File(ProotShell.shareStatus(ctx).hostPath, "$SHARE_REL/$pluginId")

    /**
     * 确保 [pluginId] 的翻译器在跑，返回 127.0.0.1 上的端口。**阻塞**（含健康检查），须在 IO 线程调。
     *
     * 失败一律给**可读原因**（容器/Node 未装、插件未落盘、端口耗尽、进程立即退出、健康超时），
     * 调用方据此如实说明，而不是让上层对着死端口假装插件在跑。
     */
    fun ensureStarted(ctx: Context, pluginId: String): Result<Int> {
        sessions[pluginId]?.let { return Result.success(it.port) }
        val lock = startLocks.computeIfAbsent(pluginId) { Any() }
        synchronized(lock) {
            sessions[pluginId]?.let { return Result.success(it.port) }
            return doEnsureStarted(ctx, pluginId)
        }
    }

    private fun doEnsureStarted(ctx: Context, pluginId: String): Result<Int> {
        if (!SAFE_ID.matches(pluginId)) {
            return fail("插件 id 不合法：$pluginId")
        }
        if (!ProotShell.rootfsReady(ctx)) {
            return fail("本机执行环境（Ubuntu 容器）尚未安装，无法启动宿主插件运行时。")
        }
        if (!NodeAddon.isInstalled(ctx)) {
            Log.w(TAG, "ensureStarted FAIL: Node 未安装（version=${NodeAddon.installedVersion(ctx)}）")
            return fail("Node 24 尚未安装，无法启动宿主插件运行时。请到设置页安装 Node。")
        }
        val hostDir = pluginDir(ctx, pluginId)
        if (!File(hostDir, "package.json").isFile) {
            Log.w(TAG, "ensureStarted FAIL: 插件未落盘 ${hostDir.absolutePath}")
            return fail("宿主插件尚未安装（缺 $SHARE_REL/$pluginId/package.json）。")
        }
        val extrasGuest = ensureTranslatorAssets(ctx)
            ?: return fail("翻译器脚本写入 extras 目录失败（磁盘满？）")
        val port = allocPort()
            ?: return fail("分配不到空闲回环端口，本次没有启动。")
        val token = newToken()
        val workDir = WORK_ROOT + pluginId
        val guestPlugin = "$GUEST_PLUGIN_ROOT/$pluginId"
        // 脚本要点：
        // 1) 每次重建工作副本（rm -rf + 重拷）：上一次跑的壳（node_modules/@deepseek-ai）与
        //    .dsh-home 可能是旧版本，留着会让「换了插件版本」看似没生效；
        // 2) 先拷插件再拷翻译器：翻译器与插件的 package.json 同目录（翻译器按 cwd 读工作副本）；
        // 3) exec node：进程必须前台常驻（脚本退出 = 服务结束）。
        val script = buildString {
            append("rm -rf $workDir && mkdir -p $workDir/.dsh-home || exit 89\n")
            append("cp -r ${ProotShell.shellQuote(guestPlugin)}/. $workDir/ || exit 91\n")
            for (f in TRANSLATOR_FILES) {
                append("cp ${ProotShell.shellQuote("$extrasGuest/$f")} $workDir/ || exit 92\n")
            }
            append("cd $workDir || exit 90\n")
            append("exec node host-translator.mjs")
            append(" --workdir $workDir")
            append(" --port \"\$PREVIEW_PORT\"")
            append(" --token ${ProotShell.shellQuote(token)}")
            append(" --dsh-home $workDir/.dsh-home\n")
        }
        val log = mutableListOf<String>()
        val resident = ProotShell.startResident(ctx, script, port, scriptMarker = SCRIPT_MARKER) { line ->
            synchronized(log) {
                log.add(line)
                while (log.size > 30) log.removeAt(0)
            }
            Log.i(TAG, "node[out] $line")
        } ?: return fail("宿主翻译器进程没能拉起（proot 环境异常）。")

        // 进程自行退出 → 摘掉在册条目（避免残留「看起来在跑」的假状态）
        val pid = pluginId
        Thread {
            runCatching { resident.process.waitFor() }
            if (sessions.remove(pid) != null) {
                Log.i(TAG, "宿主翻译器自行退出：$pid")
                // P2 第 2 步 A：运行时退出 ⇒ 它注册的工具/提示词段立刻从工具体系撤下
                // （否则模型还会看到已失效的 dsh__* 工具，调用只能拿到运行时不在的失败）
                DshHostToolRegistry.unregister(pid)
                runCatching { resident.scriptFile.delete() }
            }
        }.apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + HEALTH_WAIT_MS
        var reachable = false
        while (System.currentTimeMillis() < deadline) {
            if (!resident.process.isAlive) {
                resident.process.waitFor(2, TimeUnit.SECONDS)
                runCatching { resident.scriptFile.delete() }
                val tail = synchronized(log) { log.takeLast(8).joinToString("\n") }
                Log.w(TAG, "ensureStarted FAIL: 进程立即退出，日志：$tail")
                return fail("宿主翻译器启动后立即退出。日志：\n$tail")
            }
            if (healthOk(port)) {
                reachable = true
                break
            }
            Thread.sleep(HEALTH_POLL_MS)
        }
        if (!reachable) {
            runCatching { resident.process.destroy() }
            runCatching { resident.scriptFile.delete() }
            Log.w(TAG, "ensureStarted FAIL: 健康检查超时 (port=$port)")
            return fail("宿主翻译器端口 $port 在 ${HEALTH_WAIT_MS / 1000}s 内未就绪，已停止。")
        }
        sessions[pluginId] = Session(pluginId, port, token, resident.process, resident.scriptFile, log)
        Log.i(TAG, "宿主翻译器已启动：$pluginId -> 127.0.0.1:$port")
        // P2 第 2 步 A（2026-12-17）：启动即读一次 /state，把插件注册的工具与提示词段接进
        // ToolRegistry 动态 provider（首次默认关，调用仍走审批）。失败/无可用产出则撤下旧贡献
        // ——「装了但没跑起来」不能留下看起来可用的工具。
        publishHostContribution(ctx, pluginId)
        return Result.success(port)
    }

    /**
     * 把插件当前 `/state` 快照发布到 [DshHostToolRegistry]；读不到快照则只撤旧贡献（不抛）。
     * 在 [doEnsureStarted] 持锁生效之后调用（[state] 依赖 `sessions[pluginId]` 已登记）。
     */
    private fun publishHostContribution(ctx: Context, pluginId: String) {
        val snap = runCatching { state(pluginId) }.getOrNull()
        if (snap != null) {
            runCatching { DshHostToolRegistry.publish(ctx, pluginId, snap) }
                .onFailure { Log.w(TAG, "publishHostContribution($pluginId) failed: ${it.message}") }
        } else {
            Log.w(TAG, "publishHostContribution($pluginId): /state 不可用，撤下该插件工具")
            DshHostToolRegistry.unregister(pluginId)
        }
    }

    /**
     * 读插件台账快照（`GET /state`）。没在跑 / HTTP 失败 / 解析失败 → null
     * （上层应展示「未运行」而不是空快照）。
     */
    fun state(pluginId: String): DshHostTranslatorState.Snapshot? {
        val s = sessions[pluginId] ?: return null
        val r = request("GET", s.port, "/state", s.token) ?: return null
        if (r.first != 200) {
            Log.w(TAG, "state($pluginId) HTTP ${r.first}")
            return null
        }
        return DshHostTranslatorState.parse(r.second)
    }

    /**
     * 调一个宿主插件注册的工具（`POST /tools/call`），返回翻译器的**原始 JSON 应答**：
     * `{"ok":true,"value":…}` / `{"ok":false,"code":"…","error":"…"}`。
     *
     * ⚠️ 这里**不是** Lab 的审批入口：接入工具体系时必须经 `ToolGateway → ApprovalGate`
     * （见类注释「安全边界」）。没在跑 / 传输失败 → null。
     */
    fun callTool(pluginId: String, tool: String, argsJson: String): String? {
        val s = sessions[pluginId] ?: return null
        val args = runCatching { JSONObject(argsJson.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
        val body = JSONObject().put("name", tool).put("args", args).toString()
        val r = request("POST", s.port, "/tools/call", s.token, body, TOOL_READ_TIMEOUT_MS) ?: return null
        if (r.first != 200) {
            Log.w(TAG, "callTool($pluginId/$tool) HTTP ${r.first}: ${r.second.take(200)}")
            return null
        }
        return r.second
    }

    /** 组装后的提示词文本（`POST /prompt`）。没在跑 / 失败 → null。 */
    fun prompt(pluginId: String): String? {
        val s = sessions[pluginId] ?: return null
        val r = request("POST", s.port, "/prompt", s.token, "{}") ?: return null
        if (r.first != 200) return null
        return runCatching { JSONObject(r.second).optString("text") }.getOrNull()
    }

    /** 停掉某插件的翻译器（SIGTERM → 宽限后 SIGKILL），并撤下它注册的工具/提示词段 */
    fun stop(ctx: Context, pluginId: String) {
        sessions.remove(pluginId)?.let(::stopSession)
        DshHostToolRegistry.unregister(pluginId)
    }

    /** rootfs 安装/重装/卸载前的强制清场（同时清空 DSH 宿主工具注册表） */
    fun stopAll(reason: String) {
        DshHostToolRegistry.clear()
        if (sessions.isEmpty()) return
        Log.i(TAG, "stopAll：$reason（${sessions.size} 个宿主翻译器）")
        sessions.keys.toList().forEach { sessions.remove(it)?.let(::stopSession) }
    }

    private fun stopSession(s: Session) {
        runCatching {
            s.process.destroy()
            if (!s.process.waitFor(2_000L, TimeUnit.MILLISECONDS)) s.process.destroyForcibly()
        }.onFailure { Log.w(TAG, "停止宿主翻译器 ${s.pluginId} 出错：${it.message}") }
        runCatching { s.scriptFile.delete() }
    }

    /**
     * 冷启动清扫上一轮 App 被杀遗留的野进程（幂等）。
     * 在册判定用**脚本文件名**（proot 命令行里带 `/tmp/rl-dshtrans-….sh`）——只比插件 id 会漏判
     * 「同 id 在跑」的会话（命令行里其实只有脚本名），那会把活进程当孤儿杀掉。
     */
    fun sweepOrphans() {
        runCatching {
            val tracked = sessions.values.map { it.scriptFile.name }.toSet()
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
            Log.w(TAG, "发现 ${ours.size} 个遗留宿主翻译器进程，清理中：$ours")
            ours.forEach { WebPreviewManager.killTree(it) }
        }.onFailure { Log.w(TAG, "sweepOrphans 失败：${it.message}") }
    }

    /**
     * 冷启动自动拉起台账里已装的宿主插件（P2 第 2 步 B，2026-12-17）。
     *
     * 单个失败不影响其它（未装容器/Node 未装时每个插件各自失败一次，日志如实记录）；
     * 已装但本次没拉起来的插件留在台账里，下次冷启动或用户在插件中心重装时再试。
     * **阻塞**（逐个 [ensureStarted] 含健康检查），须在后台/IO 线程调用。
     */
    fun startInstalled(ctx: Context) {
        val installed = DshHostPluginStore.load(ctx)
        if (installed.isEmpty()) return
        Log.i(TAG, "冷启动拉起已装宿主插件：${installed.size} 个")
        for (rec in installed) {
            runCatching { ensureStarted(ctx, rec.id) }
                .onFailure { Log.w(TAG, "startInstalled(${rec.id}/${rec.pkgName}) 失败：${it.message}") }
        }
    }

    // ── 资产 / 端口 / 令牌 / HTTP ─────────────────────────────────────────

    /**
     * 把 assets 里的翻译器脚本落到 extras（内容不一致才覆盖；extras 不在 rootfs 里 ⇒
     * 重装 rootfs 不会清掉它，和 MCP 桥脚本同法）。返回 guest 内目录或 null。
     */
    private fun ensureTranslatorAssets(ctx: Context): String? = runCatching {
        val dir = File(ProotShell.extrasDir(ctx), EXTRAS_REL)
        for (f in TRANSLATOR_FILES) {
            val text = ctx.assets.open("$ASSET_DIR/$f").reader(Charsets.UTF_8).use { it.readText() }
            val target = File(dir, f)
            if (!target.isFile || target.readText(Charsets.UTF_8) != text) {
                target.parentFile?.mkdirs()
                target.writeText(text, Charsets.UTF_8)
                Log.i(TAG, "翻译器脚本已更新：${target.absolutePath}")
            }
        }
        GUEST_TRANSLATOR_DIR
    }.getOrNull()

    private fun allocPort(): Int? = runCatching {
        ServerSocket().use { s ->
            s.bind(InetSocketAddress("127.0.0.1", 0))
            s.localPort
        }
    }.getOrNull()

    private fun newToken(): String {
        val b = ByteArray(16)
        rng.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    /** 健康探活：比 TCP 可连更严一档——要真的 `GET /health` 200（HTTP 服务起全了才算好） */
    private fun healthOk(port: Int): Boolean {
        val r = request("GET", port, "/health", null, readTimeoutMs = 800) ?: return false
        return r.first == 200
    }

    /** 回环 HTTP 一次往返；传输层失败 → null（不抛）。 */
    private fun request(
        method: String,
        port: Int,
        path: String,
        token: String?,
        body: String? = null,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): Pair<Int, String>? = runCatching {
        val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection)
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = readTimeoutMs
        conn.useCaches = false
        if (token != null) conn.setRequestProperty("x-dsh-host-token", token)
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("content-type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        conn.disconnect()
        code to text
    }.getOrNull()

    private fun fail(msg: String): Result<Int> = Result.failure(IllegalStateException(msg))
}
