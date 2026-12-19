package com.rokidlab.phone.ai

import android.content.Context
import android.util.Log
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.platform.ProotShell
import com.rokidlab.phone.util.namedThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * AIUI agent（.aix）项目打包与本地托管。
 *
 * 背景：用户通过对话让 Agent 生成 AIUI 项目（save_code_file 逐个写文件，
 * 源码真相在 Lab 共享盘 projectsRoot/aiui_projects/<project>/，容器内即 /mnt/lab/aiui_projects/…，
 * 用户可在文件管理器直接改），本模块把该项目目录打包成
 * .aix（本质是 zip：VERSION / app.json / app.js / AGENTS.md / pages 目录）。
 *
 * 下发/打开新链路（2026-09 打通）：不再让眼镜走官方下载安装（AgentStore /
 * AddNativeAgent 会被 REMOTE_SYNC purge），而是把 .aix 直传眼镜开发者
 * WebServer 落盘 device-protected files/aiui/package/cxr/<原名>.aix，
 * 再由 CXR Sys 通道 Sys_AIUI_Start 让官方 AiuiPackageManager 直接渲染。
 * [hostAix] 及其下载目录逻辑保留仅作历史/兜底参考。
 */
object AiuiProject {
    private const val TAG = "AiuiProject"

    /** 官方 ink 全彩主题名（仅手机预览注入；眼镜单色绿光屏不支持，眼镜包强制剥离 theme） */
    const val COLOR_THEME_FULL = "yodaos-sprite-full"

    /** 眼镜开发者 WebServer（AssistServer 内 WebServerService）固定监听端口 */
    private const val GLASSES_WEB_PORT = 8848

    /**
     * 眼镜 WebServer 的开关落点（2026-12-07 反编译 AssistServer 1.30.012 实证）。
     *
     * `WebServerService.configWebServer()` 读 `Settings.Global` 的这个键：为 1 才绑 8848。
     * 键名与组件名属固件内部约定，若 OTA 后拉起失效，按同法重新反编译
     * `/product/app/RokidSpriteAssistServer/RokidSpriteAssistServer.apk` 核对
     * `WebServerService.configWebServer` 里的 const-string。
     */
    private const val GLASSES_WS_SETTING_KEY = "rokid_er_remote_transmission"
    private const val GLASSES_WS_COMPONENT =
        "com.rokid.os.sprite.assistserver/com.rokid.glass.webserver.WebServerService"

    /**
     * 官方 AIUI（REMOTE_SYNC 策略）在眼镜上的落盘目录。
     *
     * 2026-10-04 抓「陀螺战士」官方下载实测确认：商店同步的包落
     * `files/aiui/package/remote_sync/<agentId>.aix`（下载中临时名
     * `<agentId>.aix.<md5前8>.download`，完成后改名）；`cxr/` 子目录只放
     * CXR 直传的包 —— 官方拉取必须扫 remote_sync。
     */
    const val OFFICIAL_AIX_DIR =
        "/data/user_de/0/com.rokid.os.sprite.assistserver/files/aiui/package/remote_sync"

    /** 打包结果 */
    data class AixResult(
        val agentId: String,
        val aixFile: File,
        val fileMd5: String,
        val pageName: String,
        val projectName: String,
    )

    /** 托管结果：.aix 下载地址 + 供眼镜同步用的 agent 目录地址（agents.json） */
    data class HostedAix(
        val aixUrl: String,
        val catalogUrl: String,
    )

    /**
     * AIUI 项目源码根目录 —— **Lab 共享盘**（2026-12-19 用户拍板：源码随做随改 + 统一管理）。
     *
     * `/mnt/lab/aiui_projects/<项目>/` ↔ 宿主 [ProotShell.sharedHostDir]`/aiui_projects/<项目>/`：
     * 有「所有文件访问」时就是文件管理器里的 `下载/Lab/aiui_projects/`（用户直接改源码），
     * 容器内 run_shell 也能直改（`/mnt/lab` 绑定），文件工具（FileWorkspace project 作用域）、
     * .aix 打包器读写的是**同一份** —— 不再有"私有镜像改了但用户看不到/用户改了但不生效"的两份拷贝。
     * 没有存储权限时宿主落点降级为 App 外部私有目录（文件管理器不可见，但容器与工具链不受影响）。
     */
    fun projectsRoot(context: Context): File {
        val root = File(ProotShell.sharedHostDir(context), "aiui_projects")
        ensureLegacyMigrated(context, root)
        return root
    }

    @Volatile
    private var legacyMigrated = false

    /**
     * 一次性迁移：把旧私有镜像（`filesDir/aiui_projects/`）与「权限从无到有」前落在
     * App 外部私有共享盘里的项目，搬进当前共享盘根目录。同名目录以现有为准（不覆盖）。
     * 每进程只跑一次；失败只记日志 —— 迁移是增强项，不能挡住正常读写。
     */
    private fun ensureLegacyMigrated(context: Context, root: File) {
        if (legacyMigrated) return
        synchronized(this) {
            if (legacyMigrated) return
            runCatching {
                if (!root.exists() && !root.mkdirs()) return
                val rootCanon = root.canonicalPath
                val sources = buildList {
                    add(File(context.filesDir, "aiui_projects"))
                    if (ProotShell.canUsePublicDownload()) {
                        context.getExternalFilesDir(null)?.let { add(File(File(it, "Lab"), "aiui_projects")) }
                    }
                }
                sources.filter { it.isDirectory && it.canonicalPath != rootCanon }.forEach { src ->
                    src.listFiles()?.forEach { child ->
                        val target = File(root, child.name)
                        if (target.exists()) return@forEach
                        if (!child.renameTo(target)) {
                            // 跨文件系统 rename 会失败（filesDir 内部存储 → 共享存储）：退化成复制
                            child.copyRecursively(target, overwrite = false)
                            child.deleteRecursively()
                        }
                    }
                    if (src.list()?.isEmpty() == true) src.delete()
                }
                Log.i(TAG, "legacy aiui_projects migrated -> ${root.absolutePath}")
            }.onFailure { Log.w(TAG, "aiui_projects migration failed: ${it.message}") }
            legacyMigrated = true
        }
    }

    /** 项目源码目录（Lab 共享盘：见 [projectsRoot]） */
    fun projectDir(context: Context, project: String): File =
        File(projectsRoot(context), sanitizeName(project))

    /** .aix 输出目录 */
    private fun packageDir(context: Context): File =
        File(context.filesDir, "aiui_packages").apply { mkdirs() }

    /** 某 agentId 对应的本地 .aix 包文件（aiui_packages/<agentId>.aix） */
    fun packageFile(context: Context, agentId: String): File =
        File(packageDir(context), "$agentId.aix")

    /**
     * 删除某 agentId 的**全部**本地包文件（绿色包 + 彩色预览包），返回删除个数。
     *
     * 为什么不能只删 [packageFile]：buildAix(colorTheme=true) 会另产 `<agentId>.color.aix`
     * （手机全彩预览专用，与绿色包并存）；删除项目/注销记录时只删绿包的话，
     * 彩色包会永久残留 —— 真机取证时 aiui_packages/ 里已堆了 5 个此类孤儿文件。
     */
    fun deletePackageFiles(context: Context, agentId: String): Int {
        if (agentId.isBlank()) return 0
        var n = 0
        listOf(packageFile(context, agentId), File(packageDir(context), "$agentId.color.aix"))
            .forEach { f -> if (f.isFile && f.delete()) n++ }
        return n
    }

    /** 全部本机 AIUI 项目名（有 app.json 才算一个项目；含**还没打包送到眼镜**的） */
    fun localProjects(context: Context): List<String> {
        val root = projectsRoot(context)
        if (!root.isDirectory) return emptyList()
        return root.listFiles()
            ?.filter { it.isDirectory && File(it, "app.json").isFile }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
    }

    /**
     * 项目展示名：AGENTS.md 的首个一级标题（生成时写的就是应用名），没有就用项目名。
     *
     * 为什么不读 app.json：它只有 pages/window 这类路由与样式配置，**没有名字字段**
     * （见 aiui-dev 技能 §1.2）。
     */
    fun projectDisplayName(context: Context, project: String): String {
        val md = File(projectDir(context, project), "AGENTS.md")
        val title = runCatching { md.takeIf { it.isFile }?.readText() }
            .getOrNull()
            ?.lineSequence()
            ?.firstOrNull { it.trim().startsWith("# ") }
            ?.trim()
            ?.removePrefix("#")
            ?.trim()
        return title?.takeIf { it.isNotEmpty() } ?: project
    }

    /**
     * 按名字找本机项目（供「刚生成、还没送到眼镜」时在手机上演示）。
     * 展示名 / 项目名精确 → 双向包含。
     *
     * ⚠️ 刻意**不做**"本机只有一个项目就用它"的兜底：用户说"打开天气查询"（内置官方智能体）时，
     * 那样会莫名其妙打开他刚做的那个项目。名字对不上就如实报没有。
     */
    fun matchLocalProject(context: Context, appName: String): String? {
        val q = appName.trim()
        if (q.isEmpty()) return null
        val qLower = q.lowercase()
        val projects = localProjects(context)
        projects.firstOrNull { it.equals(q, ignoreCase = true) }?.let { return it }
        projects.firstOrNull { projectDisplayName(context, it).equals(q, ignoreCase = true) }?.let { return it }
        return projects.firstOrNull {
            val d = projectDisplayName(context, it).lowercase()
            val p = it.lowercase()
            p.contains(qLower) || qLower.contains(p) || d.contains(qLower) || qLower.contains(d)
        }
    }

    /**
     * 把"用户/模型嘴里的项目名"解析成**真实存在的项目文件夹名**。
     *
     * ## 为什么必须有它（2026-10-10 用户反馈）
     * 用户是按**应用名**叫项目的 —— 管理页/回复里显示的可能是中文显示名（AGENTS.md 标题）
     * 或带后缀的登记名（如「AIUI 自检 (aiui-selftest)」），而落盘与文件工具用的是**文件夹名**
     * （`aiui-selftest`）。模型把应用名原样当 `project` 传进来时，[projectDir] 找不到目录
     * ⇒ 一律"项目不存在" —— 用户看到的就是"让它改 AIUI 项目总说找不到"。
     *
     * 解析顺序：
     *  1. 原名直查目录（模型多数时候给的就是正确文件夹名，这里最省）；
     *  2. 忽略大小写的文件夹名精确；
     *  3. 显示名（AGENTS.md 标题）精确；
     *  4. 双向包含 —— **只在唯一命中时采用**：`html` 同时像 `html-test` / `html-games` 时
     *     宁可不猜（改错项目比如实报错更糟）。
     *
     * ⚠️ 刻意不复用 [matchLocalProject] 的宽松包含：那个给"演示打开"用，这里会改文件，判据必须更严。
     *
     * @return 真实项目文件夹名；null = 解析不出（确实不存在）
     */
    fun resolveProjectName(context: Context, name: String): String? {
        val q = name.trim()
        if (q.isEmpty()) return null
        if (projectDir(context, q).isDirectory) return sanitizeName(q)
        val projects = localProjects(context)
        projects.firstOrNull { it.equals(q, ignoreCase = true) }?.let { return it }
        projects.firstOrNull { projectDisplayName(context, it).equals(q, ignoreCase = true) }?.let { return it }
        val qLower = q.lowercase()
        return projects.filter {
            val d = projectDisplayName(context, it).lowercase()
            val p = it.lowercase()
            p.contains(qLower) || qLower.contains(p) || d.contains(qLower) || qLower.contains(d)
        }.singleOrNull()
    }

    /** 本地 .aix 文件名 → 合法 agentId（眼镜 cxr 目录文件名 / Sys_AIUI_Start 包名）。 */
    fun agentIdFromFileName(fileName: String): String {
        val base = fileName.trim().substringBeforeLast('.', fileName)
        return sanitizeName(base).ifEmpty { UUID.randomUUID().toString() }
    }

    /**
     * 官方拉取副本的 agentId：由眼镜端原始 agentId 确定性派生（`official_` 前缀）。
     *
     * 刻意**不复用**原始 agentId（2026-10-04 与用户确认）：眼镜 cxr 目录里的官方包必须
     * 保持原封不动 —— 同 ID 的话，修改后重装会覆盖眼镜上的官方包且无法回滚。
     * 确定性派生保证「重复拉取幂等」：同一条官方包拉两次得到同一记录，不产生重复条目。
     */
    fun officialAgentId(originalId: String): String =
        sanitizeName("official_${originalId.trim()}").ifEmpty { UUID.randomUUID().toString() }

    /**
     * 从 .aix（zip）里解析应用展示名，供官方拉取时命名记录/项目：
     * 1) AGENTS.md 的首个一级标题（与 [projectDisplayName] 同款约定）；
     * 2) 任一页面 `<script def>` JSON 的 navigationBarTitleText（官方包无 AGENTS.md 时的来源）；
     * 都取不到返回 null（调用方兜底 agentId）。
     */
    fun parseAixDisplayName(aix: File): String? {
        return runCatching {
            java.util.zip.ZipFile(aix).use { zip ->
                val byName = LinkedHashMap<String, java.util.zip.ZipEntry>()
                val en = zip.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (!e.isDirectory) byName[e.name.removePrefix("/").removePrefix("package/")] = e
                }
                byName["AGENTS.md"]?.let { e ->
                    zip.getInputStream(e).bufferedReader(Charsets.UTF_8).readText()
                        .lineSequence()
                        .firstOrNull { it.trim().startsWith("# ") }
                        ?.trim()?.removePrefix("#")?.trim()?.takeIf { it.isNotEmpty() }
                }?.let { return@runCatching it }
                for ((name, e) in byName) {
                    if (!name.endsWith(".ink")) continue
                    val text = zip.getInputStream(e).bufferedReader(Charsets.UTF_8).readText()
                    val m = Regex("<script\\s+def[^>]*>([\\s\\S]*?)</script>").find(text) ?: continue
                    val def = runCatching { JSONObject(m.groupValues[1].trim()) }.getOrNull() ?: continue
                    def.optString("navigationBarTitleText").takeIf { it.isNotBlank() }
                        ?.let { return@runCatching it }
                }
                null
            }
        }.getOrNull()
    }

    /**
     * 把 .aix（zip）解包为**可编辑的项目源码目录**（aiui_projects/<project>/），
     * 供官方拉取后的「修改 → 重打包 → ink 宿主演示」链路使用。
     *
     * 条目名归一与 [com.rokidlab.phone.aiui.AixBundleReader] 同款：剥开头 `/` 与
     * `package/` 前缀，跳过 __MACOSX 与目录条目；二进制资源原样落盘。
     * agentId 写入 `.rokid_agent_id` sidecar（buildAix 打包时复用同一 ID，保持记录对齐）。
     *
     * @return null = 成功；否则为失败原因（可直接用于工具回复）
     */
    fun unpackAixToProject(context: Context, aix: File, project: String, agentId: String): String? {
        if (!aix.isFile) return ".aix 文件不存在：${aix.absolutePath}"
        if (project.isBlank()) return "项目名为空"
        val dest = projectDir(context, project)
        return runCatching {
            // 审计修 2026-10-26：旧实现先删旧项目再开 zip——坏包（非 zip / 缺 app.json）会把可编辑
            // 源码清空。现在先校验 zip 可打开且含归一化后的 app.json 条目，通过后才删旧目录解压
            val hasAppJson = java.util.zip.ZipFile(aix).use { zip ->
                zip.entries().asSequence().any { e ->
                    !e.isDirectory && e.name.removePrefix("/").removePrefix("package/") == "app.json"
                }
            }
            if (!hasAppJson) return@runCatching "无效的 .aix 包（缺 app.json），旧项目未改动：${aix.name}"
            dest.deleteRecursively()
            if (!dest.mkdirs()) return@runCatching "无法创建项目目录：${dest.absolutePath}"
            java.util.zip.ZipFile(aix).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    val clean = e.name.removePrefix("/").removePrefix("package/")
                    if (clean.isEmpty() || clean.startsWith("__MACOSX")) continue
                    val out = File(dest, clean)
                    // 防 zip-slip：条目路径必须落在项目目录内
                    if (!out.canonicalPath.startsWith(dest.canonicalPath + File.separator)) continue
                    out.parentFile?.mkdirs()
                    zip.getInputStream(e).use { ins -> out.outputStream().use { ins.copyTo(it) } }
                }
            }
            runCatching { File(dest, ".rokid_agent_id").writeText(agentId) }
            if (!File(dest, "app.json").isFile) {
                return@runCatching "解包结果缺少 app.json（不是有效的 AIUI 包）：${aix.name}"
            }
            null
        }.getOrElse { "解包失败：${it.message ?: it.javaClass.simpleName}" }
    }

    /**
     * 从眼镜 logcat 缓冲提取官方（商店下载）AIUI 的 agentId 清单与 agentId→名称映射。
     *
     * 为什么靠日志而不是列目录（2026-10-04 实测，此处留痕避免重蹈）：
     *  - shell 用户读不了 AssistServer 私有目录（/data/user_de/... Permission denied，
     *    生产版 adb root 不可用、无 su、run-as 不适用系统应用）→ adb sync / cp 兜底全走不通；
     *  - WebServer openFileList 有媒体目录白名单（/storage/emulated/0 可列，
     *    /sdcard、/data 私有路径一律静默返回空 data）→ 不能用它做清单；
     *  - 但 AssistServer 每次与云端同步都会把完整 agent 清单打进 logcat
     *    （AIUI_AgentAppManager syncAgentList agentId=...），云端 JSON 响应行还带
     *    "agentId":"...","agentName":"..." 相邻字段 —— 缓冲区未被冲掉时即可还原清单。
     *
     * @return null = ADB 通道不可用；否则 (agentId 清单, agentId→名称映射)
     */
    fun listOfficialAgents(app: LabApplication): Pair<List<String>, Map<String, String>>? {
        val adb = app.cxrL.getAdbShellClient() ?: return null
        // 正则刻意不含双引号字符：adb 传输层会剥双引号破坏正则（实测教训），
        // 用 `.` 匹配 JSON 的引号字符；眼镜 logcat 也不支持 -a 选项（老版 logcat）。
        // -t 4000 只取最近 4000 行：logcat -d 全量 dump 经蓝牙隧道要 10s+，限行后秒级；
        // syncAgentList 每次云端同步都打，近期缓冲内必然有。
        // 清单三来源（一次 logcat 全抓）：
        //  1) syncAgentList agentId=<id> —— 云端同步时打（缓冲冲掉后拿不到）
        //  2) agentId":"<id>","agentName":"<名>" —— 云端同步 JSON 响应（带名字）
        //  3) remote_sync/<id>.aix —— 引擎 openPackage/解包日志：用户在眼镜上**单独启动**
        //     任一 AIUI 时必然出现（眼镜上没有 AI 列表页，逐个启动是常态操作）→ id 进清单，
        //     名字由拉取后包内解析补全
        val out = adb.executeShellCommand(
            "logcat -d -t 4000 | grep -aoE 'syncAgentList agentId=[0-9a-f]{32}|" +
                "agentId.:.?[0-9a-f]{32}.{0,3}agentName.:.?[^,}]+" +
                "|remote_sync.[0-9a-f]{32}.aix'",
            timeoutMs = 20_000,
        )
        val ids = LinkedHashSet<String>()
        val names = HashMap<String, String>()
        Regex("syncAgentList agentId=([0-9a-f]{32})").findAll(out).forEach { ids.add(it.groupValues[1]) }
        Regex("remote_sync.?([0-9a-f]{32})")   // openPackage 日志里 .aix 前是引号或路径分隔
            .findAll(out)
            .forEach { ids.add(it.groupValues[1]) }
        // 字符类排除 \r\n：`[^,}]` 在 Kotlin findAll 里会跨行吞并后续输出（实测教训，
        // 名字被污染成 "陀螺战士"\nagentId...），grep -o 是逐行的、这里不是
        Regex("agentId.:.?([0-9a-f]{32}).{0,3}agentName.:.?([^,}\\r\\n]+)").findAll(out).forEach {
            val name = it.groupValues[2].trim().trim('"', ' ', '\t')
            if (name.isNotEmpty()) {
                ids.add(it.groupValues[1])
                names[it.groupValues[1]] = name
            }
        }
        return ids.toList() to names
    }

    /** 已见官方 agent 清单的本地持久化文件（agentId→名称）。眼镜日志缓冲有限
     *  （syncAgentList 行会被高频日志冲掉），落一份在手机端：registry 被删后
     *  仍可凭清单 + WebServer downloadFile 全量重建，不再依赖日志时机。 */
    private fun officialListFile(context: Context): File =
        File(context.filesDir, "aiui_official_list.json")

    fun saveOfficialList(context: Context, names: Map<String, String>) {
        if (names.isEmpty()) return
        runCatching {
            val json = org.json.JSONObject()
            names.forEach { (id, name) -> json.put(id, name) }
            // 原子写（2026-10-17 审计修，走同包的 [writeTextFileAtomically]）：
            // 裸 writeText 在写入中途被杀会留下**半截 JSON** —— loadOfficialList 解析失败
            // 按 emptyMap 兜底，整份官方清单**静默清零**，registry 被删后重建能力随之失效。
            writeTextFileAtomically(officialListFile(context), json.toString())
        }
    }

    fun loadOfficialList(context: Context): Map<String, String> = runCatching {
        val f = officialListFile(context)
        if (!f.isFile) return emptyMap()
        val json = org.json.JSONObject(f.readText())
        val out = LinkedHashMap<String, String>()
        json.keys().forEach { id -> out[id] = json.optString(id) }
        out
    }.getOrDefault(emptyMap())

    /**
     * 从眼镜拉取一个文件到手机（走开发者 WebServer POST /server/downloadFile）。
     *
     * 2026-10-04 实测：downloadFile 无路径白名单，可直拉 AssistServer 私有目录的
     * .aix（2338872 字节与引擎日志 size 完全一致）；失败响应为 JSON（HTTP 非 2xx 或
     * content-type=application/json），成功响应为二进制文件流。
     *
     * @return null = 成功；否则为失败原因（可直接用于工具回复）
     */
    fun pullAixFromGlasses(context: Context, remotePath: String, localFile: File): String? {
        val app = context.applicationContext as? LabApplication ?: return "应用上下文异常"
        // 8848 WebServer 按需启动 / 空闲 90s 自毁，先探活+按需拉起
        ensureGlassesWebServer(app)
        localFile.parentFile?.mkdirs()
        // 与上传同款双线路兜底：WiFi 回环中继 + 蓝牙隧道逐一试（见 uploadAcrossRoutes 注释）。
        // 每条线路重试前先删掉上次可能写入的半截文件，避免失败残留被当成功。
        val endpoints = runBlocking(Dispatchers.IO) {
            app.routeManager.allHttpEndpoints(app.glassesIp, GLASSES_WEB_PORT)
        }
        if (endpoints.isEmpty()) return "no route（WiFi 与蓝牙隧道均不可用）"
        val failures = mutableListOf<String>()
        for (ep in endpoints) {
            runCatching { if (localFile.exists()) localFile.delete() }
            val err = try {
                postAixDownload(remotePath, ep.host, ep.port, localFile)
            } catch (e: IOException) {
                "${e.javaClass.simpleName}: ${e.message}"
            }
            if (err == null) return null
            failures += "${ep.host}:${ep.port} $err"
            Log.w(TAG, "download via ${ep.host}:${ep.port} failed: $err")
        }
        return failures.joinToString("; ").ifEmpty { "下载失败（无明细）" }
    }

    /** 单次 HTTP 文件下载（不换线路）；null = 成功，否则为失败原因 */
    private fun postAixDownload(remotePath: String, ip: String, port: Int, localFile: File): String? {
        val url = URL("http://$ip:$port/server/downloadFile")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            // .aix 可达数 MB，蓝牙隧道吞吐约 1-2Mbps，读超时放宽到 120s
            conn.readTimeout = 120_000
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            DataOutputStream(conn.outputStream).use { out ->
                out.writeBytes("filePath=${URLEncoder.encode(remotePath, "UTF-8")}")
            }
            val code = conn.responseCode
            val contentType = conn.contentType.orEmpty()
            if (code !in 200..299 || contentType.contains("application/json")) {
                // 错误响应：JSON（errorCode/errorMsg）
                val body = if (code in 200..299) {
                    conn.inputStream.bufferedReader().readText()
                } else {
                    conn.errorStream?.bufferedReader()?.readText().orEmpty()
                }
                return "眼镜下载接口响应异常（HTTP $code）：${body.take(120)}"
            }
            conn.inputStream.use { ins -> localFile.outputStream().use { ins.copyTo(it) } }
            if (!localFile.isFile || localFile.length() <= 0) return "下载内容为空：$remotePath"
            Log.i(TAG, "postAixDownload: $remotePath -> ${localFile.length()} bytes")
            return null
        } finally {
            conn.disconnect()
        }
    }

    private fun sanitizeName(name: String): String =
        name.trim().replace(Regex("[^\\w\\-\\u4e00-\\u9fa5]"), "_")

    /**
     * 校验单个 .ink 页面是否满足 AIUI SFC 规范，防止渲染空白/黑屏。
     *
     * 规范四块（见 aiui-dev skill）：`<script def>`（页面级 JSON 配置）、
     * `<script setup>`（export default 逻辑）、`<page>`（WXML 模板根）、`<style>`。
     * 引擎只认 `<page>` 作模板根；若模型写成 Vue 风格 `<template>`/`<script>`，
     * 渲染层无法解析页面 → 只剩 window 背景色（黑屏，真机实测 17:01 复现）。
     *
     * @return null = 合规；否则为错误原因（可直接拼进工具回复让模型重写）
     */
    fun validateInkContent(content: String): String? {
        val hasDef = Regex("<script\\s+def(\\s|>)").containsMatchIn(content)
        val hasSetup = Regex("<script\\s+setup(\\s|>)").containsMatchIn(content)
        val hasPage = Regex("<page(\\s|>)").containsMatchIn(content)
        val hasTemplate = Regex("<template(\\s|>)").containsMatchIn(content)
        // 裸 <script>（无 def/setup 属性）会被引擎当作普通脚本执行，
        // export default 无法识别为页面对象 → Exported default must be an object（真机实测）
        val hasBareScript = Regex("<script\\s*>").containsMatchIn(content) ||
            Regex("<script>").containsMatchIn(content)
        return when {
            hasWechatMethodsWrapper(content) ->
                "页面用了微信小程序的 `methods: { ... }` 包裹方法，ink 运行时不认这个结构：" +
                    "方法必须平铺在 export default 顶层（data/onLoad/onKeyDown/onTapItem/tick… 都是顶层字段）。" +
                    "否则 this.xxx() 全部是 undefined，onLoad 第一句就抛 `TypeError: not a function`，" +
                    "整页永远停在 data 的初始占位值（真机实测 today-news：时间 --:--、定位中、无新闻）。" +
                    "请把 methods 块整体删掉、里面的方法直接移到 export default 对象里（见 lab-runtime §6）"
            undefinedThisMethods(content).isNotEmpty() -> {
                val names = undefinedThisMethods(content).joinToString("、")
                "页面里调用了 this.$names() 但这些方法没有定义（真机实测 today-news v3：整页重写时漏掉 enter()/back()，" +
                    "单击/双击直接抛 TypeError: not a function 没反应）。请把这些方法补成 export default 顶层的方法；" +
                    "若是框架内置方法（如 setData）请保留原名不要改。"
            }
            hasLocalDateClock(content) ->
                "页面用 `new Date()` 取时间，但 ink wasm 里的 Date 被虚拟化（真机实测 today-news v3：显示 9月2日 22:15，" +
                    "而真实是 12月7日 11:01）。取真实时间必须调用工具 `globalThis.Lab.callTool('get_current_time', {}, cb)`，" +
                    "从回执「当前时间：2026年12月7日 星期一 11:01」里解析时刻与日期。" +
                    "（需要相对计时/节流间隔时用 Date.now()，它不受影响。）"
            hasTemplate && !hasPage ->
                "不能使用 <template> 作为页面根标签（这是 Vue 写法）。" +
                    "请按 AIUI .ink 四块结构重写：<script def>（页面配置 JSON）+ <script setup>（export default 逻辑）+ <page>（WXML 模板根）+ <style>（样式）"
            !hasPage ->
                "缺少 <page>…</page> 模板根块。请按 AIUI .ink 四块结构重写：" +
                    "<script def>（页面配置 JSON）+ <script setup>（export default 逻辑）+ <page>（WXML 模板根）+ <style>（样式）"
            !hasSetup ->
                "缺少 <script setup> 逻辑块（必须 export default 页面对象，data/onLoad/setData 都写在这里）。" +
                    "注意不能用裸 <script>（引擎不认，会报 Exported default must be an object），标签必须带 setup 属性"
            hasBareScript ->
                "页面里出现了不带属性的裸 <script> 块（引擎会把它当普通脚本执行，export default 无法导出页面对象）。" +
                    "请把逻辑写到 <script setup> 里（export default 页面对象），不要使用裸 <script>"
            !hasDef ->
                "缺少 <script def> 页面配置块（JSON：navigationBarTitleText 等）。请补上 <script def>…</script>"
            else -> null
        }
    }

    /**
     * 检测微信小程序风格的 `methods: { ... }` 包裹（ink 运行时不支持，2026-12-07 today-news 真机事故）。
     *
     * ink 的页面对象就是普通对象：data / onLoad / onKeyDown / 业务方法全部平铺在 export default 顶层。
     * 一旦把方法塞进 `methods:` 子对象，引擎不会把它们挂到页面实例上，`this.tick()` 即为 undefined
     * → onLoad 首句抛 `TypeError: not a function`，后续取数全部中断，页面停在初始占位值。
     *
     * 误报防御：只认 `methods` 后紧跟 `:` 与 `{` 的对象字面量形态，且先剥掉行注释/块注释与字符串字面量，
     * 避免「文档注释里提到 methods:{}」或「文案里有 methods: {」被误杀（宁可漏放，不可错拦合法生成）。
     */
    internal fun hasWechatMethodsWrapper(content: String): Boolean {
        return Regex("""\bmethods\s*:\s*\{""").containsMatchIn(stripCommentsAndStrings(content))
    }

    /**
     * 剥掉 JS 注释与字符串字面量后再做静态匹配，避免「注释里提到某写法」或「文案里有该字样」误杀。
     * 宁可漏放，不可错拦合法生成（拦错会阻断 agent 的工具循环）。
     */
    private fun stripCommentsAndStrings(content: String): String = content
        .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        .replace(Regex("""//[^\n]*"""), " ")
        .replace(Regex("""'(?:\\.|[^'\\])*'"""), "''")
        .replace(Regex("""\u0022(?:\\.|[^"\\])*\u0022"""), "''")
        .replace(Regex("""`(?:\\.|[^`\\])*`"""), "''")

    /**
     * 检测页面里用 `new Date()` 取真实时间（2026-12-07 today-news v3 事故：显示 9月2日 22:15）。
     *
     * ink wasm 里的 Date 被虚拟化，拿到的时刻/日期完全错；真实时间只能走 get_current_time 工具。
     * ⚠️ 只拦 `new Date(...)`，不拦 `Date.now()`——后者用于节流/双击时间窗的相对时间差，仍然有效。
     */
    internal fun hasLocalDateClock(content: String): Boolean =
        Regex("""\bnew\s+Date\s*\(""").containsMatchIn(stripCommentsAndStrings(content))

    /**
     * 检测 `this.xxx()` 调用了但页面对象里没有定义 xxx（2026-12-07 today-news v3 事故：
     * 整页重写时 enter()/back() 只有调用没有定义 → this.enter() 抛 TypeError，单击没反应）。
     *
     * 做法：在 <script setup> 里取所有 `this.M()` 调用名，减去所有顶层 `M(...) {` 定义名与框架内置白名单。
     * 差集非空即返回（按出现顺序）。字符串/注释先剥离；白名单覆盖 setData 等宿主注入方法。
     * 保守原则：只认 setup 块内的显式调用，拿不准的（别名 self.x()/间接调用）不拦。
     */
    internal fun undefinedThisMethods(content: String): List<String> {
        val setup = Regex("""<script\s+setup[^>]*>([\s\S]*?)</script>""")
            .find(content)?.groupValues?.get(1) ?: return emptyList()
        val clean = stripCommentsAndStrings(setup)
        val builtin = setOf(
            "setData", "getData", "triggerEvent", "selectComponent", "createSelectorQuery",
            "callTool", "onHostMessage", "hasOwnProperty", "toString", "valueOf"
        )
        // 顶层方法定义：data/onLoad/enter() { ... } 形态（含带参）
        val defined = Regex("""(?:^|[,{\s])([A-Za-z_][\w]*)\s*\([^)]*\)\s*\{""")
            .findAll(clean).map { it.groupValues[1] }.toSet() + builtin
        // 调用名（保持出现顺序、去重）
        val called = Regex("""this\.([A-Za-z_][\w]*)\s*\(""")
            .findAll(clean).map { it.groupValues[1] }.distinct()
        return called.filterNot { it in defined }.toList()
    }

    /**
     * 生成时拦截「官方文档有、本宿主未配置」的 API（2026-11-17）。
     *
     * 背景：aiui-dev 技能文档同步官方 main，可能**超前**于本端内嵌的 ink runtime 与
     * 自托管宿主能力（lab-runtime.md §0.3/§9.01 有书面警告，但模型不总是遵守）。
     * 与其在真机上页面报 `Host capability … not configured` 再人工排查，不如在
     * save_code_file 落盘前静态扫描，直接拒绝并给纠偏提示 —— 模型在工具循环里
     * 收到反馈即可自动重写，闭环无需用户介入。
     *
     * ⚠️ 名单只收「调用必失败」的宿主能力，宁缺毋滥：文档超前但 runtime 已实现的
     * 不拦（真机可跑），拿不准的不拦（避免误杀合法代码阻断生成）。
     */
    private val UNCONFIGURED_HOST_APIS: List<Pair<Regex, String>> = listOf(
        Regex("""navigator\s*\.\s*geolocation\b""") to
            "navigator.geolocation 在本宿主**未配置**（调用必抛 Host capability … not configured）。" +
                "取位置请改用端侧工具：`globalThis.Lab.callTool('get_location', {}, cb)`，" +
                "返回一句人话（地址+经纬度），必须解析进页面主数据字段（见 lab-runtime §9.01）",
        Regex("""navigator\s*\.\s*maps\b""") to
            "navigator.maps（系统导航）在本宿主**未配置**。" +
                "导航/路线需求改用 Lab.callTool 工具口获取位置信息后页面内自行展示",
    )

    /** 供测试/诊断：拦截名单规模（名单只收「调用必失败」的能力，规模要钉住防手滑扩大） */
    internal fun unconfiguredHostApiCount(): Int = UNCONFIGURED_HOST_APIS.size

    /**
     * 扫描生成内容里对宿主未配置 API 的调用（[UNCONFIGURED_HOST_APIS]）。
     * @return 命中时的报错文案（含全部命中项与改法）；未命中返回 null
     */
    fun validateHostCapabilities(content: String): String? {
        val hits = UNCONFIGURED_HOST_APIS.mapNotNull { (pattern, hint) ->
            if (pattern.containsMatchIn(content)) hint else null
        }
        if (hits.isEmpty()) return null
        return "调用了本宿主未配置的 API，落盘被拦截：\n" +
            hits.joinToString("\n") { "- $it" } +
            "\n（本宿主可用的能力清单见 lab-runtime.md；官方文档超前于 runtime 的部分一律以 lab-runtime 为准）"
    }

    /**
     * 打包前整体校验项目是否满足 AIUI 规范（源文件 → .aix 的守门员）。
     *
     * 覆盖：项目镜像存在、app.json 可解析且 pages 含入口、pages 下全部 .ink
     * 均符合 SFC 规范。不合规时返回可直接给模型/用户的具体错误，让其在
     * 工具循环中重写对应文件，而不是把坏页面打进 .aix 再黑屏。
     *
     * @return null = 可打包；否则为错误原因
     */
    fun validateAiuiProject(context: Context, project: String): String? {
        val src = projectDir(context, project)
        if (!src.isDirectory) {
            return "项目“$project”还没生成完整（私有镜像缺失）。请先用“保存代码文件”工具生成完整 AIUI 项目（至少 app.json 与 pages/index/index.ink）"
        }
        val appJson = File(src, "app.json")
        if (!appJson.isFile) return "项目“$project”缺少 app.json（页面清单），无法打包。请先用“保存代码文件”工具生成"
        val json = runCatching { JSONObject(appJson.readText()) }.getOrNull()
            ?: return "项目“$project”的 app.json 不是合法 JSON，请检查后重新生成"
        val pages = json.optJSONArray("pages")
        if (pages == null || pages.length() == 0) {
            return "项目“$project”的 app.json 缺少 pages 页面清单（须含 \"pages/index/index\"），请修正"
        }
        // 逐元素匹配入口页（org.json 的 toString 存在分隔符/转义差异风险，不用 contains）
        val hasIndex = (0 until pages.length()).any { i ->
            pages.optString(i).trim().trim('"').let { it == "pages/index/index" || it.endsWith("/index") }
        }
        Log.i(TAG, "validateAiuiProject: project=$project app.json pages=${pages.toString()} hasIndex=$hasIndex")
        if (!hasIndex) {
            return "项目“$project”的 app.json 的 pages 未包含入口页 \"pages/index/index\"，请修正"
        }
        val pagesDir = File(src, "pages")
        val inkFiles = if (!pagesDir.isDirectory) emptyList() else
            pagesDir.walkTopDown().filter { it.isFile && it.name.endsWith(".ink") }.toList()
        if (inkFiles.isEmpty()) {
            return "项目“$project”缺少页面文件（pages/…/*.ink），请先用“保存代码文件”工具生成"
        }
        for (f in inkFiles) {
            val rel = f.relativeTo(src).path.replace('\\', '/')
            val err = validateInkContent(runCatching { f.readText() }.getOrDefault(""))
            if (err != null) return "项目“$project”的 $rel 不符合 AIUI 页面规范：$err"
        }
        return null
    }

    /**
     * 把项目目录打包为 .aix。
     * 补缺省：VERSION 缺失时生成 UUID；app.json 缺失时报错（页面清单是必需）；
     * 要求存在 pages/index/index.ink（agent 首页入口，打开负载默认指向它）。
     *
     * colorTheme 语义（彩色显示只有手机预览支持，眼镜是单色绿光屏）：
     *  - false（默认）：打包时**强制剥离** app.json 的 theme 字段 —— 无论源码里 AI 写了什么，
     *    眼镜包永远走运行时默认（单色绿）主题，结构上杜绝彩色包被推上眼镜。
     *  - true：打包时注入 "theme":"yodaos-sprite-full"（官方全彩主题），输出独立文件
     *    [packageFile] 同目录的 `<agentId>.color.aix`（不覆盖绿色包）；agentId 不变，
     *    登记表/打开链路照常。仅供 open_aiui_app(color=true, target=phone) 手机预览使用。
     *
     * @return null = 打包失败（原因见日志）
     */
    fun buildAix(context: Context, project: String, appName: String, colorTheme: Boolean = false): AixResult? {
        val src = projectDir(context, project)
        if (!src.isDirectory) {
            Log.w(TAG, "buildAix: project dir missing: ${src.absolutePath}")
            return null
        }
        // 打包前整体合规校验（含所有 .ink 的 <page> 根块检查），
        // 防止 Vue 风格 <template> 页面被打进 .aix → 眼镜渲染空白黑屏
        val projectErr = validateAiuiProject(context, project)
        if (projectErr != null) {
            Log.w(TAG, "buildAix: project invalid: $projectErr")
            return null
        }

        val agentIdFile = File(src, ".rokid_agent_id")
        val agentId: String = runCatching { agentIdFile.readText().trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: UUID.randomUUID().toString().also { fresh ->
                runCatching { agentIdFile.writeText(fresh) }
            }
        // AGENTS.md 可选，缺失时补一个默认说明，避免包不完整
        if (!File(src, "AGENTS.md").isFile) {
            runCatching {
                File(src, "AGENTS.md").writeText("# $appName\n\n对话生成的 AIUI 智能体应用。\n", Charsets.UTF_8)
            }
        }
        // app.js 可选，缺失时补最小生命周期钩子
        if (!File(src, "app.js").isFile) {
            runCatching {
                File(src, "app.js").writeText(
                    "export default {\n  onLaunch() { console.log('$appName - Launch'); },\n  onShow() { console.log('$appName - Show'); },\n  onHide() { console.log('$appName - Hide'); },\n};\n",
                    Charsets.UTF_8,
                )
            }
        }
        // VERSION 绝不能写 LLM 可能产生的任意 UUID（曾实测写入官方内置 agentId
        // cxr-card=1dc902f4-...，眼镜会把它当 REMOTE_SYNC 官方条目 purge 掉）。
        // 同时 agentId 固定不变会让同名覆盖包在眼镜端永远 “Version match,
        // skipping extraction”，修复内容从不被引擎加载。故 VERSION 改为基于
        // 打包内容（排除 VERSION/.rokid_*）的内容指纹（uuid 形状）：内容变→
        // 指纹变→引擎重新解压 runtime 缓存；内容不变→指纹幂等（idempotent）。
        runCatching { File(src, "VERSION").writeText(contentVersion(src)) }

        val aix = if (colorTheme) File(packageDir(context), "$agentId.color.aix") else packageFile(context, agentId)
        runCatching {
            if (!colorTheme) {
                // 源码变了之后旧的彩色包就是陈年脏数据，绿色包重打包时顺手清掉
                File(packageDir(context), "$agentId.color.aix").delete()
            }
            aix.delete()
            ZipOutputStream(aix.outputStream().buffered()).use { zos ->
                src.walkTopDown().filter { it.isFile }.forEach { f ->
                    // 排除我方内部 sidecar（agentId 真相源，不打进包）
                    if (f.name.startsWith(".rokid_")) return@forEach
                    val entryName = f.relativeTo(src).path.replace('\\', '/')
                    zos.putNextEntry(ZipEntry(entryName))
                    if (entryName == "app.json") {
                        // theme 收口点：彩色包注入全彩主题，眼镜包强制剥离——
                        // 无论 AI 在源码 app.json 里写了什么，双端各拿各的
                        val themed = runCatching {
                            JSONObject(f.readText().trim().ifEmpty { "{}" }).apply {
                                if (colorTheme) put("theme", COLOR_THEME_FULL) else remove("theme")
                            }.toString()
                        }.getOrNull()
                        if (themed != null) {
                            zos.write(themed.toByteArray(Charsets.UTF_8))
                        } else {
                            f.inputStream().use { it.copyTo(zos) }
                        }
                    } else {
                        f.inputStream().use { it.copyTo(zos) }
                    }
                    zos.closeEntry()
                }
            }
        }.onFailure {
            Log.e(TAG, "buildAix: zip failed (colorTheme=$colorTheme)", it)
            return null
        }
        Log.i(TAG, "buildAix ok: agentId=$agentId size=${aix.length()} -> ${aix.absolutePath}")
        return AixResult(
            agentId = agentId,
            aixFile = aix,
            fileMd5 = md5Hex(aix),
            pageName = "pages/index/index",
            projectName = project,
        )
    }

    /**
     * 极简 HTTP server：托管 .aix 供下载（支持 Range 断点续传，供下载器 resume），
     * 并在 /agents.json 暴露「native agent 目录」供眼镜 JsaiAiuiHostProvider 同步
     * （眼镜把该 URL 当作 agentListUrl：拉到的条目即视为合法 REMOTE_SYNC 包，
     * 不会被周期 syncAgentList 取消/purge，且会自动下载列表内 url 指向的 .aix）。
     */
    private class AixHttpServer(
        private val file: File,
        private val meta: CatalogMeta,
    ) {
        /** 目录条目元数据（用于拼 agents.json；url 端口在 server 起好后可知） */
        data class CatalogMeta(
            val agentId: String,
            val agentName: String,
            val agentDesc: String,
            val fileMd5: String,
            val nativeVersion: String,
            val inkVersion: String,
        )

        private val serverSocket = ServerSocket(0, 8, InetAddress.getByName("0.0.0.0"))
        val port: Int get() = serverSocket.localPort

        private val running = AtomicReference(true)
        private val thread = namedThread("aiui-project-io") {
            val buf = ByteArray(64 * 1024)
            while (running.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (e: Exception) {
                    if (running.get()) Log.e(TAG, "server accept error", e)
                    break
                }
                try {
                    socket.use { s ->
                        s.soTimeout = 15_000
                        // 审计修 2026-10-26：整个请求只建一个 BufferedReader——旧实现读完请求行后
                        // 又对同一输入流新建第二个 reader，第一个 reader 的 8KB 缓冲已吞掉整个请求头，
                        // 第二个永远读不到 → Range 头恒解析不到、连接卡满 15s soTimeout
                        val reader = s.getInputStream().bufferedReader()
                        val req = reader.readLine()?.trim() ?: return@use
                        // 仅处理 GET，其余回 501
                        val parts = req.split(" ")
                        if (parts.size < 2 || parts[0] != "GET") {
                            writeText(s, "501 Not Implemented", "text/plain", "")
                            return@use
                        }
                        val rawPath = parts[1].substringBefore('?').substringBefore('#')
                        val basename = rawPath.trim('/').substringAfterLast('/')
                        var rangeFrom = 0L
                        var rangeTo = file.length() - 1
                        var hasRange = false
                        // 读剩余请求头，识别 Range: bytes=from-to（审计修 2026-10-26：复用同一个 reader）
                        while (true) {
                            val header = reader.readLine()?.trim() ?: break
                            if (header.isEmpty()) break
                            if (header.startsWith("Range:", ignoreCase = true)) {
                                val m = Regex("[^\\d]*(\\d*)\\s*-\\s*(\\d*)").find(header.substringAfter(':'))
                                if (m != null) {
                                    hasRange = true
                                    m.groupValues[1].toLongOrNull()?.let { rangeFrom = it }
                                    m.groupValues[2].toLongOrNull()?.let { rangeTo = it }
                                }
                            }
                        }
                        when {
                            // 眼镜同步目录：JsaiAiuiHostProvider 取顶层 data 数组
                            basename == "agents.json" ->
                                writeText(s, "200 OK", "application/json; charset=utf-8", catalogJson())
                            // .aix 下载（支持 Range 续传）
                            basename == file.name || basename.endsWith(".aix") -> {
                                if (hasRange) {
                                    writeResponse(s, "206 Partial Content", "application/octet-stream", file, rangeFrom, rangeTo)
                                } else {
                                    writeResponse(s, "200 OK", "application/octet-stream", file, 0, file.length() - 1)
                                }
                            }
                            else -> writeText(s, "404 Not Found", "text/plain", "not found")
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "server request error", e)
                }
            }
        }.apply { isDaemon = true }

        fun start() {
            thread.start()
            Log.i(TAG, "AixHttpServer listening on port $port for ${file.name}")
        }

        fun stop() {
            running.set(false)
            runCatching { serverSocket.close() }
        }

        /** 眼镜同步目录 JSON：顶层 data 数组（extractAgentArrayFromResponse 优先取 data） */
        private fun catalogJson(): String {
            val base = "http://127.0.0.1:$port"
            val entry = JSONObject()
                .put("modelVendor", "native") // 必须命中眼镜 ALLOWED_MODEL_VENDORS={native,cut}
                .put("agentId", meta.agentId)
                .put("agentName", meta.agentName)
                .put("agentDesc", meta.agentDesc)
                .put("agentLogo", "")
                .put("url", "$base/${file.name}")
                .put("filePath", "")
                .put("nativeVersion", meta.nativeVersion)
                .put("inkVersion", meta.inkVersion)
                .put("fileMd5", meta.fileMd5)
                .put("permissions", JSONArray())
            return JSONObject()
                .put("code", 1)
                .put("msg", "SUCCESS")
                .put("data", JSONArray().put(entry))
                .toString()
        }

        /** 纯文本/JSON 响应（agents.json、错误页） */
        private fun writeText(socket: java.net.Socket, status: String, contentType: String, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val out = socket.getOutputStream()
            val head = StringBuilder()
                .append("HTTP/1.1 ").append(status).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Content-Length: ").append(bytes.size).append("\r\n")
                .append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray())
            out.write(bytes)
            out.flush()
        }

        private fun writeResponse(
            socket: java.net.Socket,
            status: String,
            contentType: String,
            bodyFile: File?,
            from: Long,
            to: Long,
        ) {
            val out = socket.getOutputStream()
            // 审计修 2026-10-26：Range 的 to 可能超出文件尾（客户端拿旧长度发续传请求），
            // 不钳制会让 Content-Length 虚高、写循环读不到那么多字节，下载端按声明长度死等 → 先钳到真实尾
            val effTo = if (bodyFile != null) minOf(to, bodyFile.length() - 1) else to
            val length = if (bodyFile != null && effTo >= from) (effTo - from + 1) else 0L
            val head = StringBuilder()
                .append("HTTP/1.1 ").append(status).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Content-Length: ").append(length).append("\r\n")
                .append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray())
            if (bodyFile != null && length > 0) {
                bodyFile.inputStream().use { ins ->
                    ins.skip(from)
                    var remaining = length
                    val buf = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val n = ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
            out.flush()
        }
    }

    /** 当前运行的托管 server（进程内同时只托管一个 .aix） */
    @Volatile
    private var currentServer: AixHttpServer? = null

    /** 当前托管的地址信息（供 Jsai_GetRequestInfo 回复眼镜目录配置用） */
    @Volatile
    private var currentHosted: HostedAix? = null

    /** 当前托管目录地址（agents.json），未托管时返回 null */
    fun currentCatalogUrl(): String? = currentHosted?.catalogUrl

    /**
     * 经 WiFi/蓝牙隧道把 .aix 上传到眼镜开发者 WebServer（POST /server/upload）。
     *
     * 服务端以原名落盘 device-protected files/aiui/package/cxr/<file.name>
     * （同名覆盖写入，不会生成 (1) 后缀；仅当目录 >5 个 .aix 时清理最旧）。
     * 之后手机端发 Sys_AIUI_Start(<file.name 去 .aix>) 即可让官方渲染层直启。
     *
     * @return null = 上传成功；否则为失败原因（直接可用于工具回复）
     */
    fun uploadAixToGlasses(context: Context, file: File): String? {
        if (!file.isFile) return ".aix 文件不存在：${file.absolutePath}"
        val app = context.applicationContext as? LabApplication
            ?: return "应用上下文异常"
        // 网络/隧道阻塞操作统一切 IO 线程，避免主线程调用（如广播）触发 NetworkOnMainThread
        return runBlocking(Dispatchers.IO) { doUploadAixToGlasses(context, app, file) }
    }

    /** [uploadAixToGlasses] 的实际逻辑（已在 IO 线程执行） */
    private fun doUploadAixToGlasses(context: Context, app: LabApplication, file: File): String? {
        // 眼镜开发者 WebServer（AssistServer 内 WebServerService，8848）空闲约 90s 自毁；
        // 未运行时两条线路终点都 ECONNREFUSED → 手机端 EOFException size=0。
        // 先探活+按需拉起，再在 WiFi/蓝牙两条线路上逐一上传；首轮失败则 force 重拉起重试。
        var ready = ensureGlassesWebServer(app)
        var err = uploadAcrossRoutes(app, file)
        if (err == null) return null

        Log.w(TAG, "uploadAixToGlasses first attempt failed: $err; force re-ensure webserver and retry")
        ready = ready or ensureGlassesWebServer(app, force = true)
        err = uploadAcrossRoutes(app, file)
        if (err == null) return null

        return aixUploadHint(ready, err)
    }

    /**
     * 在全部可用线路（WiFi 回环中继 + 蓝牙隧道）上逐一上传 .aix，任一成功即返回 null。
     *
     * 与旧 uploadOnce 只走 resolve 选中的单条线路不同：两条线路物理独立，
     * 一条的 8848 转发失败不代表另一条也失败（虽然终点同为 8848，起点可达性不同）。
     * 失败时把每条线路的报错拼进 err，供 aixUploadHint 分流。
     */
    private fun uploadAcrossRoutes(app: LabApplication, file: File): String? {
        val endpoints = runBlocking(Dispatchers.IO) {
            app.routeManager.allHttpEndpoints(app.glassesIp, GLASSES_WEB_PORT)
        }
        if (endpoints.isEmpty()) return "no route（WiFi 与蓝牙隧道均不可用）"
        val failures = mutableListOf<String>()
        for (ep in endpoints) {
            try {
                val err = postAixUpload(file, ep.host, ep.port)
                if (err == null) return null
                failures += "${ep.host}:${ep.port} $err"
            } catch (e: IOException) {
                failures += "${ep.host}:${ep.port} ${e.javaClass.simpleName}: ${e.message}"
            }
        }
        return failures.joinToString("; ").ifEmpty { "上传失败（无明细）" }
    }

    /** [deleteOnce] 结果：成功 / 文件不存在（继续试下一候选路径） */
    private const val DEL_OK = "OK"
    private const val DEL_NOT_FOUND = "NOT_FOUND"

    /**
     * 删除眼镜端 .aix 文件（管理页"删除"用）。
     *
     * 走眼镜开发者 WebServer 官方删除接口 POST /server/deleteFile（逆向自
     * WebControllerDeleteFileHandler：form 参数 filePath=绝对路径，无路径白名单，
     * WebServer 运行在 AssistServer 进程内 → 可删其私有 cxr 目录）。依次尝试：
     *  - /sdcard/Download/<agentId>.aix（/server/upload 落盘目录 SD_HTTP_TRANSFER_DIR）
     *  - AssistServer 私有 device-protected files/aiui/package/cxr/<agentId>.aix（渲染目录）
     *
     * @return null = 删除成功；否则为失败原因（直接可用于提示）
     */
    fun deleteAixOnGlasses(context: Context, agentId: String): String? {
        if (agentId.isBlank()) return "agentId 为空"
        val app = context.applicationContext as? LabApplication
            ?: return "应用上下文异常"
        return runBlocking(Dispatchers.IO) {
            ensureGlassesWebServer(app)
            val candidates = listOf(
                "/sdcard/Download/$agentId.aix",
                "/data/user_de/0/com.rokid.os.sprite.assistserver/files/aiui/package/cxr/$agentId.aix",
            )
            var notFound = 0
            var lastErr: String? = null
            for (path in candidates) {
                val r = deleteOnce(app, path)
                if (r == DEL_OK) return@runBlocking null
                if (r == DEL_NOT_FOUND) notFound++
                lastErr = r
            }
            // 显式返回：原写法 if/else 结果被丢弃，全未找到时回的却是原始错误码(B5)
            return@runBlocking if (notFound == candidates.size) "眼镜上未找到该应用的 .aix 文件"
            else lastErr ?: "删除失败"
        }
    }

    /**
     * 单次删除请求；DEL_OK=成功，DEL_NOT_FOUND=文件不存在，其余为失败原因
     */
    private fun deleteOnce(app: LabApplication, path: String): String {
        return try {
            // 与上传/下载同款双线路兜底（allHttpEndpoints）：WiFi 与蓝牙逐一试。
            val endpoints = runBlocking(Dispatchers.IO) {
                app.routeManager.allHttpEndpoints(app.glassesIp, GLASSES_WEB_PORT)
            }
            if (endpoints.isEmpty()) return "无法连接到眼镜（WiFi 与蓝牙隧道均不可用）"
            var lastErr = ""
            for (ep in endpoints) {
                val r = try {
                    postAixDelete(path, ep.host, ep.port)
                } catch (e: IOException) {
                    "${e.javaClass.simpleName}: ${e.message}"
                }
                // 成功或「文件不存在」（业务结论，换线路也无意义）直接返回
                if (r == DEL_OK || r == DEL_NOT_FOUND) return r
                lastErr = "${ep.host}:${ep.port} $r"
                Log.w(TAG, "delete via ${ep.host}:${ep.port} failed: $r")
            }
            lastErr.ifEmpty { "删除请求失败（无明细）" }
        } catch (e: Exception) {
            Log.e(TAG, "deleteAixOnGlasses failed: $path", e)
            "删除请求失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** 单次 HTTP 删除请求（不换线路）；DEL_OK=成功，DEL_NOT_FOUND=文件不存在，其余为失败原因 */
    private fun postAixDelete(path: String, ip: String, port: Int): String {
        val url = URL("http://$ip:$port/server/deleteFile")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            DataOutputStream(conn.outputStream).use { out ->
                out.writeBytes("filePath=${URLEncoder.encode(path, "UTF-8")}")
            }
            val code = conn.responseCode
            val body = if (code in 200..299) {
                conn.inputStream.bufferedReader().readText()
            } else {
                conn.errorStream?.bufferedReader()?.readText().orEmpty()
            }
            if (code !in 200..299) return "眼镜删除服务响应异常（HTTP $code）：${body.take(120)}"
            Log.i(TAG, "deleteAixOnGlasses: $path -> $body")
            return when {
                body.contains("delete success") -> DEL_OK
                body.contains("not exist") -> DEL_NOT_FOUND
                else -> "眼镜端删除失败：${body.take(120)}"
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 上次 ensureGlassesWebServer 探活/广播的时间戳（节流用） */
    @Volatile
    private var lastWebServerEnsureAt = 0L

    /** 上次 ensureGlassesWebServer 是否真的探到 8848 活着（节流只认成功，失败不吞重试） */
    @Volatile
    private var lastWebServerAlive = false

    /**
     * 把上传/探活阶段的一堆错误文本归类成可直接给用户看的提示。
     * 纯函数（无 Android 依赖），供 JVM 单测覆盖三种失败形态。
     *
     * 判据来自 2026-12-07 真机日志：8848 未就绪时两条线路都是
     * `unexpected end of stream` / `EOFException size=0`；线路本身不通时
     * `allHttpEndpoints` 直接返回空（no route）。
     */
    internal fun aixUploadHint(webServerReady: Boolean, errText: String): String {
        val t = errText.lowercase()
        val downSignals = listOf(
            "unexpected end of stream", "eofexception", "end of stream",
            "size=0", "connection refused", "econnrefused", "reset by peer",
        )
        val noRouteSignals = listOf("no route", "没有可用线路", "均不可用", "timeout", "timed out")
        return when {
            !webServerReady && downSignals.any { t.contains(it) } ->
                "眼镜端开发者服务（8848）未就绪，已尝试自动拉起仍失败。" +
                    "请确认眼镜 AssistServer 已启动后重试。原文：$errText"
            !webServerReady || noRouteSignals.any { t.contains(it) } ->
                "连不上眼镜：WiFi 与蓝牙隧道均不可用，请确认眼镜已配对并连接。" +
                    "原文：$errText"
            else -> "上传到眼镜失败：$errText"
        }
    }

    /**
     * 真实探活眼镜 8848 WebServer：在**所有**可用线路上发一个轻量 GET，
     * 只要拿到任意 HTTP 响应码就说明服务在监听（GET / 即使 404 也算活着）。
     * 走 allHttpEndpoints 双线路，任一通即可。
     */
    private fun probeWebServerAlive(app: LabApplication): Boolean {
        val endpoints = runBlocking(Dispatchers.IO) {
            app.routeManager.allHttpEndpoints(app.glassesIp, GLASSES_WEB_PORT)
        }
        for (ep in endpoints) {
            var conn: HttpURLConnection? = null
            try {
                conn = URL("http://${ep.host}:${ep.port}/").openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                conn.responseCode // 任意状态码都证明 8848 有 HTTP 服务在监听
                Log.i(TAG, "probeWebServerAlive: 8848 up via ${ep.host}:${ep.port}")
                return true
            } catch (e: Exception) {
                Log.d(TAG, "probeWebServerAlive via ${ep.host}:${ep.port} failed: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
        return false
    }

    /**
     * 在眼镜上真正拉起 8848 WebServer（经 ADB-over-蓝牙/WiFi 隧道执行 shell）。
     *
     * ⚠️ 2026-12-07 真机 + 反编译实证，**别再改回纯广播**：
     *  1. 旧协议 `am broadcast -a com.rokid.glass.er.webserver.command --es cmd running_start`
     *     在当前固件（systemVersion 1.30.012）已是**死代码**：`WebCmdReceiver` 类还在、
     *     onReceive 里也认 running_start，但它的注册方法 `regest()` 在整个 APK 里
     *     **没有任何调用点**（dexdump 全量核对）⇒ 接收器从未注册 ⇒ 广播 result=0 却
     *     无人处理，8848 永远起不来。这就是「广播成功但上传 EOF size=0」的真因。
     *  2. 真正的开关是 `Settings.Global` 的 `rokid_er_remote_transmission`：
     *     `WebServerService.configWebServer()` 在 FROM_INIT 时读它，为 1 才 `startWebServer()`
     *     （绑 8848，并回写 1）。
     *  3. 但 `onDestroy()` 会走 `stopWebServer()` 把该键**写回 0**。所以必须
     *     「stopservice → 立刻 put 1 → startservice」**在同一条 shell 里原子执行**，
     *     让新实例 onCreate 读到 1；否则旧实例销毁时会把刚写的 1 冲掉（已踩）。
     */
    private fun startWebServerOnGlasses(app: LabApplication) {
        val cmd = "am stopservice -n $GLASSES_WS_COMPONENT; " +
            "settings put global $GLASSES_WS_SETTING_KEY 1; " +
            "am startservice -n $GLASSES_WS_COMPONENT"
        runCatching {
            val adb = app.cxrL.getAdbShellClient()
            if (adb == null) {
                Log.w(TAG, "ensureGlassesWebServer: AdbShellClient unavailable (tunnel route down)")
            } else {
                val out = adb.executeShellCommand(cmd, timeoutMs = 12_000)
                Log.i(TAG, "ensureGlassesWebServer: restart webserver -> ${out.take(300)}")
            }
        }.onFailure { Log.w(TAG, "ensureGlassesWebServer restart failed", it) }
    }

    /**
     * 确保眼镜 8848 WebServer 就绪，返回是否探活成功。
     *
     * 与旧实现的三处关键不同（2026-12-07 双线路上传失败驱动，别改回去）：
     *  1. 拉起后**真实 HTTP 探活**，不再盲 sleep 2.5s 就当成功；
     *  2. 探活失败**退避重拉起**最多 3 轮（启动慢/隧道抖动都能兜住）；
     *  3. 节流只认「上次探活成功 + 30s 内」，失败不吞重试；force=true 供重试强制重来。
     *
     * 拉起方式见 [startWebServerOnGlasses]：当前固件上**广播已是死代码**，改走
     * Settings.Global(`rokid_er_remote_transmission`) + 原子重启 WebServerService。
     */
    private fun ensureGlassesWebServer(app: LabApplication, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && lastWebServerAlive && now - lastWebServerEnsureAt < 30_000) return true

        // 服务可能已被别的模块拉起，先探活，避免无谓重启
        if (probeWebServerAlive(app)) {
            lastWebServerEnsureAt = System.currentTimeMillis()
            lastWebServerAlive = true
            return true
        }
        // 没起来 → 原子重启服务 + 退避重探
        val delays = longArrayOf(2500L, 2000L, 2000L)
        for (delay in delays) {
            startWebServerOnGlasses(app)
            Thread.sleep(delay)
            if (probeWebServerAlive(app)) {
                lastWebServerEnsureAt = System.currentTimeMillis()
                lastWebServerAlive = true
                return true
            }
        }
        lastWebServerEnsureAt = System.currentTimeMillis()
        lastWebServerAlive = false
        return false
    }

    /** 单次 HTTP multipart 上传（不换线路）；null = 成功，否则为失败原因 */
    private fun postAixUpload(file: File, ip: String, port: Int): String? {
        val boundary = "----RokidLabAix" + System.currentTimeMillis()
        val url = URL("http://$ip:$port/server/upload")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            // .aix 可能数百 KB，蓝牙隧道吞吐约 1-2Mbps，读超时放宽到 90s
            conn.readTimeout = 90_000
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            DataOutputStream(conn.outputStream).use { out ->
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"upfile\"; filename=\"${file.name}\"\r\n")
                out.writeBytes("Content-Type: application/octet-stream\r\n\r\n")
                file.inputStream().use { ins ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }
            val code = conn.responseCode
            val body = if (code in 200..299) {
                conn.inputStream.bufferedReader().readText()
            } else {
                conn.errorStream?.bufferedReader()?.readText().orEmpty()
            }
            if (code !in 200..299) return "眼镜上传服务响应异常（HTTP $code）：${body.take(200)}"
            val ok = runCatching { JSONObject(body).optBoolean("isSuccess") }.getOrDefault(false)
            if (!ok) return "眼镜上传服务返回异常：${body.take(200)}"
            Log.i(TAG, "uploadAixToGlasses ok: ${file.name} (${file.length()}B) via $ip:$port")
            return null
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 启动托管并返回地址；先停掉旧的。
     * @return [HostedAix]（.aix 下载地址 + agents.json 目录地址），失败 null
     */
    fun hostAix(
        aix: File,
        agentId: String,
        agentName: String,
        agentDesc: String,
        fileMd5: String,
        nativeVersion: String = "0.0.74",
        inkVersion: String = "",
    ): HostedAix? {
        currentServer?.stop()
        val server = AixHttpServer(
            aix,
            AixHttpServer.CatalogMeta(
                agentId = agentId,
                agentName = agentName,
                agentDesc = agentDesc,
                fileMd5 = fileMd5,
                nativeVersion = nativeVersion,
                inkVersion = inkVersion,
            ),
        )
        return try {
            server.start()
            currentServer = server
            // 注意：不能用 127.0.0.1 作为下载地址——眼镜无独立网络，下载请求经 NetProxy
            // 上行走官方 Rokid AI App(com.rokid.sprite.aiapp) 的代理应答器（CXR 链路宿主），
            // 官方 App 对 loopback 代理挂起不响应 → 眼镜下载超时被 sync cancel(code=499)。
            // 改用手机局域网 IP（server 绑 0.0.0.0），官方中继将其当作普通外网请求转发回
            // 手机本机，即可命中我们的 AixHttpServer。取不到 IP 时兜底 127.0.0.1。
            val host = phoneReachableIp() ?: "127.0.0.1"
            val base = "http://$host:${server.port}"
            HostedAix(aixUrl = "$base/${aix.name}", catalogUrl = "$base/agents.json").also {
                currentHosted = it
            }
        } catch (e: Exception) {
            Log.e(TAG, "hostAix failed", e)
            server.stop()
            currentHosted = null
            null
        }
    }

    /**
     * 取手机上一个官方 App（同机）可回环访问的非回环 IPv4：
     * 优先 wlan，其次其它接口（rmnet 等），全部失败返回 null。
     */
    private fun phoneReachableIp(): String? {
        try {
            val interfaces = java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
            // 第一轮优先 wlan
            val wlan = interfaces.firstOrNull { it.isUp && it.name.contains("wlan") }?.let(::firstIpv4)
            if (wlan != null) return wlan
            // 第二轮其它已启用接口
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback || nif.name.contains("wlan")) continue
                firstIpv4(nif)?.let { return it }
            }
        } catch (e: Exception) {
            Log.w(TAG, "phoneReachableIp failed", e)
        }
        return null
    }

    private fun firstIpv4(nif: NetworkInterface): String? {
        val addrs = java.util.Collections.list(nif.inetAddresses)
        return addrs.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }?.hostAddress
    }

    /** 文件 MD5（32 位小写十六进制，AgentFileVerifier 期望格式） */
    fun md5Hex(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 计算项目源码内容指纹（uuid v4 形状），用作 .aix 内 VERSION。
     *
     * 排除 VERSION 与 .rokid_*（避免自指递归）：内容不变指纹幂等；
     * 任一源码文件路径或内容变化 → 指纹变化 → 眼镜 Ink 引擎判定
     * version mismatch → 重新解压 runtime 缓存（见 [buildAix] 注释）。
     */
    private fun contentVersion(src: File): String {
        val md = MessageDigest.getInstance("MD5")
        src.walkTopDown()
            .filter { it.isFile && it.name != "VERSION" && !it.name.startsWith(".rokid_") }
            .sortedBy { it.relativeTo(src).path }
            .forEach { f ->
                md.update(f.relativeTo(src).path.toByteArray(Charsets.UTF_8))
                f.inputStream().use { ins ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                    }
                }
            }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20)}"
    }
}
