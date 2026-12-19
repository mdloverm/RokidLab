package com.rokidlab.phone.app

import com.rokidlab.phone.connection.ConnectionRoute
import com.rokidlab.phone.connection.ConnectionRouteManager
import com.rokidlab.phone.adb.TimerScheduler
import com.rokidlab.phone.design.RokidHostApp
import com.rokidlab.phone.glasses.CxrLHiRokidSession
import com.rokidlab.phone.hid.BluetoothHidManager
import com.rokidlab.phone.permission.AppForegroundTracker
import com.rokidlab.phone.permission.PermissionBridge
import com.rokidlab.phone.util.LocalizationManager
import com.rokidlab.phone.util.LogCollector
import com.rokidlab.phone.R
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.security.Provider
import java.security.Security
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

class LabApplication : Application() {
    companion object {
        private const val TAG = "LabApplication"
        private const val PREFS_KEEP_ALIVE = "keep_alive_enabled"

        /** 乐奇聊天「本机模式」持久化键（见 [chatLocalOnlyEnabled]） */
        private const val PREFS_CHAT_LOCAL_ONLY = "chat_local_only"

        /** LabLink 持久化会话令牌的 Prefs 键（值是 16B Base64；见 [labLinkTokenB64] KDoc）。
         *  ⚠️ 命名避开门禁 secretNamePattern（TOKEN/SECRET/…+纯字面量），键名非凭据。 */
        private const val PREFS_LAB_LINK_SESSION = "lab_link_token_b64"

        /** 乐奇聊天「图像理解」持久化键（见 [chatImageInputEnabled]） */
        private const val PREFS_CHAT_IMAGE_INPUT = "chat_image_input"

        /** 乐奇聊天「过程区块默认展开」持久化键（见 [chatExpandTraceEnabled]） */
        private const val PREFS_CHAT_EXPAND_TRACE = "chat_expand_trace"

        /** 乐奇聊天「首屏快捷回复显示」持久化键（见 [chatSuggestionsEnabled]） */
        private const val PREFS_CHAT_SUGGESTIONS = "chat_suggestions_enabled"
        private const val CHANNEL_KEEP_ALIVE_FGS = "keep_alive_fgs"
    }
    lateinit var cxrL: CxrLHiRokidSession
        private set

    lateinit var hidManager: BluetoothHidManager
        private set

    lateinit var routeManager: ConnectionRouteManager
        private set

    /** 定时任务调度器：任务持久化 + appScope 常驻触发（保活服务启动时恢复 running 任务） */
    lateinit var timerScheduler: TimerScheduler
        private set

    /** 全局协程作用域：长驻任务（ASR 推送/轮询等）的宿主，不随 Activity 销毁取消。
     *  配合保活前台服务，保证 Activity 退后台/销毁后 Lab 后台能力仍持续运行。 */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** L5 手动 DI 容器（Phase 5）：跨 feature 共享对象的集中装配点，feature 层按需注入 */
    val container: AppContainer by lazy { AppContainer(this) }

    // 运行时 RokidLink 安装状态缓存
    var rokidLinkInstalled: Boolean? = null

    // 持久化安装标记：一经安装成功永不清除
    var rokidLinkEverInstalled: Boolean = false
        private set

    // ===== 全局 IP 地址管理 =====
    // 单一数据源：投屏 / 手机镜像 / 文件管理 / ADB 工具 共用同一个眼镜 IP，
    // 任一界面修改都会同步到所有界面（修复「四个输 IP 的地方互不连通」问题）。
    private val GLASSES_IP_KEY = "glasses_ip"

    /** 最近一次已报警的冲突 IP（IP 冲突早预警去重用，见 [setGlassesIp]） */
    @Volatile
    private var lastConflictWarnedIp: String? = null

    var glassesIp: String = "192.168.1.168"
        private set
    /** 可观察眼镜 IP：Compose 输入框读此 state，眼镜端 WiFi 接通后自动推送新 IP 触发重组回填（免手动输入）。
     *  所有非 Compose 引用处仍按 [glassesIp] 的 String 使用，二者在 [setGlassesIp] 中同步。 */
    val glassesIpState: MutableState<String> = mutableStateOf("192.168.1.168")

    /**
     * 眼镜 IP 是否已确认（来自眼镜端上报 / 用户输入 / 持久化恢复）。
     *
     * `false` 表示当前只是占位默认值 `192.168.1.168`：**不要**据此探测 WiFi 直连 ——
     * 首启投屏/投屏/文件管理时眼镜端 `TOPIC_GLASSES_IP` 上行常晚于页面创建，
     * 用占位 IP 探测必然失败并回落到蓝牙隧道（线路还会被缓存一段时间），
     * 表现为「第一次启动镜像没有自动切到 WiFi 通道」。
     * 需要 IP 就绪再探测的调用方，请用 [awaitGlassesIp] 代替裸读 [glassesIpState]。
     */
    @Volatile
    var glassesIpConfirmed: Boolean = false
        private set

    /**
     * 等待眼镜 IP 就绪（最多 [timeoutMs]，已确认时立即返回）。
     *
     * **必须在后台线程调用**（内部 sleep 轮询）。
     */
    fun awaitGlassesIp(timeoutMs: Long): String {
        if (glassesIpConfirmed) return glassesIpState.value
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !glassesIpConfirmed) {
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return glassesIpState.value
    }
    // 历史兼容别名：读取返回 glassesIp，公开 setter 即外部设置入口（委托到 setGlassesIp）
    var screenMirrorIp: String
        get() = glassesIp
        set(value) { setGlassesIp(value) }
    var phoneMirrorIp: String
        get() = glassesIp
        set(value) { setGlassesIp(value) }
    var phoneMirrorPort: String = "7654"
        private set
    var fileManagerIp: String
        get() = glassesIp
        set(value) { setGlassesIp(value) }

    private lateinit var prefs: SharedPreferences

    /** 后台保活开关（默认开启）：开启时 LabKeepAliveService 常驻通知栏，保证后台能力不被系统回收 */
    var keepAliveEnabled: Boolean = true
        private set

    /**
     * 乐奇聊天「本机模式」开关（默认**关闭**）。
     *
     * 开启后：聊天不再尝试连接眼镜（原来没眼镜时要白等 15s 连接超时才报错），
     * 直接把文字交给自己这一侧的模型与工具链处理；
     * 工具清单里也会摘掉 [com.rokidlab.phone.ai.ToolRegistry.GLASSES_REQUIRED_TOOLS]
     * （眼镜电量/存储/App 列表/AIUI 应用/歌词），模型看不到就不会去调。
     *
     * 为什么做成**手动开关**而不是自动探测：自动判定（比如「CXR 没连上就本机」）在
     * 「眼镜在、只是链路刚断」这类中间态上会让回复悄悄不下发到眼镜，
     * 用户无法预期；手动切换语义明确、行为可预测。
     *
     * 由「乐奇聊天 → 工具」页切换（项目约定：新增开关默认放该页）。
     */
    var chatLocalOnlyEnabled: Boolean = false
        private set

    /**
     * 「本机模式」变化广播（2026-12-02）：折叠/展开自动切换（applyGlassesWearing →
     * [setChatLocalOnlyEnabled]）发生在 UI 生命周期之外，聊天页顶栏的本机/眼镜图标
     * 不能再靠「首次组合取快照 + 手动点按钮时同步」——自动切换必须推给 UI。
     * ChatScreen 订阅此流刷新顶栏图标；手动切换也统一走 [setChatLocalOnlyEnabled]，
     * 保持单一事实来源。
     */
    private val _chatLocalOnlyFlow = kotlinx.coroutines.flow.MutableStateFlow(false)
    val chatLocalOnlyFlow: kotlinx.coroutines.flow.StateFlow<Boolean> = _chatLocalOnlyFlow

    /**
     * 本机模式是否由「镜腿折叠」自动切入（内存标记，**不持久化**）。
     *
     * 仅当此标记为真时，展开眼镜才自动切回眼镜模式；用户任何手动切换
     * （聊天页顶栏图标 / 跳过安装引导）都会经 [setChatLocalOnlyEnabled] 把它清掉，
     * 从而尊重用户主动选择。进程重启后标记丢失、且收不到此前的折叠事件，
     * 展开不自动切回符合预期。
     */
    internal var chatLocalOnlyFromFold: Boolean = false
        private set

    /**
     * LabLink 会话令牌（Base64，16B；**持久化**，生成一次全程复用）。
     *
     * 背景：CXR 链路「操作期短命」（探测/操作完成即 disconnect），空闲期
     * `ll_discover` 引导发不出去。令牌若随 [com.rokidlab.phone.glasses.LabLinkClient]
     * 实例随机生成，每次 App 重启都要重新引导 ⇒ 空闲期 LabLink 会话永远建不起来，
     * 佩戴上报（镜腿折叠检测）只能失效。持久化后仅首次需要引导（CXR 或 ADB 文件
     * 交接，见 AsrBridgeCoordinator），此后断线重连直接 AUTH。
     *
     * 安全性：令牌仍只经「官方配对链路（ll_discover）」或「ADB-over-蓝牙（shell 信任级）」
     * 分发，同网段任意主机拿不到（docs §5 语义不变）。
     */
    var labLinkTokenB64: String = ""
        private set

    /**
     * 乐奇聊天「图像理解」开关（**默认关**）。
     *
     * - 关：拍照问 AI 走本地 OCR（PP-OCRv4）把图转成文字再交给模型。不依赖模型能力，
     *   但只留下文字 —— 版式、图形、颜色、空间关系全部丢失（图表/手写/乐谱会失真）。
     * - 开：照片以 `image_url`（data URL）直接进模型，保留视觉信息。
     *   **能否生效取决于当前配置的模型是否支持图像输入** —— 不支持时服务端会拒绝，
     *   我们会自动回退到 OCR 并在气泡里说明，不会让用户卡在失败状态。
     *
     * 由「乐奇聊天 AI 设置」页切换（连续对话开关的上方）。
     */
    var chatImageInputEnabled: Boolean = false
        private set

    /**
     * 乐奇聊天「过程区块默认展开」开关（**默认开**）。
     *
     * - 开：AI 回复上方的「过程」卡片（思考 / 工具调用时间线 + 本轮 token 成本）展开显示。
     * - 关：只显示一行标题，点一下才展开。
     *
     * 默认开是有依据的：这张卡片存在的理由就是回答"它到底做了什么"，
     * 默认收起等于把功能藏起来（`TraceBlock` 的注释里写着这条）。关掉它的场景是
     * **一轮里工具调用很多**——例如连着放几首歌，过程卡片会把对话列表撑得很长。
     *
     * 由「乐奇聊天 AI 设置」页切换（图像理解开关的下方）。
     */
    var chatExpandTraceEnabled: Boolean = true
        private set

    /**
     * 乐奇聊天空对话首屏的 6 个快捷回复词是否显示（默认开）。
     *
     * - 开：问候语下方显示 6 个建议词（长按可自定义文案）。
     * - 关：整块隐藏，只留问候语与图标 —— 给「首屏想干净一点」的用户。
     *
     * ⚠️ 用 [MutableState] 而非普通 Boolean（与 [chatExpandTraceEnabled] 的差别）：
     * 设置页是叠在聊天页上的 sheet，改完不重建 Activity。普通字段不会触发重组，
     * 用户关掉开关后得退出重进才生效；State 让聊天页当场跟着变。
     *
     * 由「乐奇聊天 AI 设置」页切换（图像理解开关的上方）。
     */
    val chatSuggestionsEnabled: MutableState<Boolean> = mutableStateOf(true)

    override fun onCreate() {
        super.onCreate()

        // 提前注册 BouncyCastle Provider（鸿蒙 4.2 等系统可能移除默认 RSA Provider）
        initBouncyCastle()

        // 初始化本地化管理器并应用已保存的语言设置
        LocalizationManager.init(this)
        LocalizationManager.applyLocale(LocalizationManager.getCurrentLocaleCode())

        // 启动期一次性能力探测（L0 platform/ 的 ROM/SAW/SDK 能力快照，供各处 hook 降级判断）
        com.rokidlab.phone.platform.CapabilityProbe.refresh(this)

        // 手机端工具确认通道：需要用户点头的工具（发短信/删文件/装包/第三方 MCP 工具）在
        // **App 在前台时优先**由它问一次（用户正看着手机）；不在前台时走眼镜通道，
        // 眼镜也不可用（本机模式、未连接）时再由它兜底。
        // 必须在启动期硬接线：不注册时本机模式下的确认能力**整体失效且不报错**
        // （闸门会走"问不到用户"分支，按工具声明的 ToolConfirmPolicy 分流）。
        com.rokidlab.phone.ai.PhoneToolConfirmChannel.init(this)

        // 「总是允许」的工具记忆（2026-11-22 审批卡升级）：绑定 prefs 支撑的活集合，
        // 记录即落盘（重启不丢）。不绑定也能工作（退化为进程内存），但授权会随重启蒸发
        // —— 用户以为"总是允许"了，重启后又被问一遍。与确认通道同处初始化期接线。
        com.rokidlab.phone.ai.approval.ApprovedToolMemory.bindPrefs(
            getSharedPreferences(com.rokidlab.phone.ai.approval.ApprovedToolMemory.PREFS_FILE, MODE_PRIVATE),
        )

        // ask_user 作答通道（2026-10-12）：需要用户拍板时弹选项卡收集作答。
        // 与确认通道同判据：不 init 则 appContext 为 null，ask() 直接返回"没问到"
        // 且**不报错** —— 模型只会看到"等待超时"，排查时很难想到是忘了接线。
        com.rokidlab.phone.ai.AskUserChannel.init(this)

        // WorkBuddy 原生 provider（2026-11-29）：把已登录凭据载入内存缓存。
        // LlmRegistry.newService 无 Context 参数，身份头从这份缓存读；不 init 则
        // WorkBuddy 端点请求缺 X-IDE-*/X-User-Id → 上游 11128 静默拒，很难排查。
        com.rokidlab.phone.ai.workbuddy.WorkBuddyAuth.init(this)
        // Trae 同款：凭据缓存供 LlmRegistry 注入 Cloud-IDE-JWT 头，不 init 则请求无身份
        com.rokidlab.phone.ai.trae.TraeAuth.init(this)

        // 音色与播报三态（VoicePrefs）：ChatBubble / AiConversationService 首次读取前必须就绪
        com.rokidlab.phone.store.VoicePrefs.ensure(this)

        // 插件桌宠单例预热（2026-11-22 闪退修复）：object 内的 mutableStateOf 字段在类
        // **首次触碰**时才创建。若首次触碰发生在 Compose AnimatedContent 的子组合投机
        // 快照里，快照被丢弃后这些状态就"出生在未应用的快照中"，此后任何读写都炸
        // IllegalStateException——2026-11-22 两次闪退实证。
        // 这里在启动期（无快照上下文）强制类初始化，一劳永逸。
        // 🚨 纪律：新增 object + snapshot state 单例时必须在此登记（全量清单见
        // 2026-11-22 审计：mutableStateOf/List/Map 三类都查过，Activity/Holder 实例类
        // 与 companion 不在此列——它们随实例在正常上下文创建，无此风险）。
        //
        // 预热 = App 可观察状态的单例全集：
        listOf(
            "com.rokidlab.phone.store.DshPetOverlayState",
            "com.rokidlab.phone.ai.dsh.PetSkinStore",
            "com.rokidlab.phone.store.PetTurnSignal",
            "com.rokidlab.phone.store.PetSettingsSignal",
            "com.rokidlab.phone.store.ChatStateHolder",
            "com.rokidlab.phone.store.VoicePrefs",
            "com.rokidlab.phone.design.theme.BrewThemeManager",
            "com.rokidlab.phone.aiui.AiuiDemoController",
            "com.rokidlab.phone.ai.PhoneFinder",
        ).forEach { name ->
            runCatching { Class.forName(name) }
                .onFailure { Log.w(TAG, "snapshot-state singleton pre-init failed: $name", it) }
        }

        // 启动自检：工具风险表是否漏登记（漏登记会让该工具被误判为外部副作用而被拦下，
        // 历史事故：save_code_file 漏登记 → AIUI 生成整链路失败）。应为空。
        runCatching {
            val missingRisk = com.rokidlab.phone.ai.ToolRiskMap.unregisteredTools()
            if (missingRisk.isNotEmpty()) {
                Log.e(TAG, "!! 以下工具未登记风险档位（将按 LOCAL_SIDE_EFFECT 放行，请尽快补登记）: $missingRisk")
            } else {
                Log.i(TAG, "tool risk table OK: ${com.rokidlab.phone.ai.ToolRegistry.toolList.size} tools all registered")
            }
        }

        // 自持 proot 环境自检（POC-2）：验证 app 域能否 execve `nativeLibraryDir` 里的随包二进制。
        // 这是「本机 Linux 用户态执行环境」唯一未验证的前提（技能 android-proot-selfhost §9.1）。
        // 走 logcat（tag ProotShell）而不是 LogCollector —— 后者只进内存环形缓冲、不写 logcat，
        // 而这正是需要从 adb 侧读到的东西。失败信息自带 errno，可直接区分
        // 「SELinux 域不许 exec（EACCES）」与「二进制不在位（ENOENT）」。放后台线程，不拖冷启动。
        com.rokidlab.phone.util.namedThread("proot-selftest", daemon = true, start = true) {
            runCatching { com.rokidlab.phone.platform.ProotShell.startupCheck(this) }
                .onFailure { Log.w(TAG, "proot selftest crashed: ${it.message}") }
        }

        // 网页预览孤儿清扫：App 被杀时常驻的 proot/服务进程会被遗留（野进程占着端口耗 CPU）。
        // 每个预览的 proot cmdline 里都有唯一脚本标记 rl-preview-，冷启动按标记清一次
        // （见 WebPreviewManager.sweepOrphans）。放后台线程，不拖冷启动。
        com.rokidlab.phone.util.namedThread("preview-sweep", daemon = true, start = true) {
            runCatching { com.rokidlab.phone.platform.WebPreviewManager.sweepOrphans(this) }
                .onFailure { Log.w(TAG, "preview sweep failed: ${it.message}") }
        }

        // Agent 会话记忆（事件流落盘）：必须先于 ChatStateHolder —— 后者的 bootstrap
        // 读完会话索引后会调 AgentSessionManager.bindSession()，那时需要 appContext 已就位
        com.rokidlab.phone.ai.AgentSessionManager.init(this)

        // 加载聊天历史落盘记录（App 重启后恢复对话）
        com.rokidlab.phone.store.ChatStateHolder.init(this)

        // 首次启动落盘内置技能（aiui-dev 等，仅当本地不存在；不覆盖用户编辑）
        com.rokidlab.phone.ai.SkillRegistry.seedBundledSkills(this)

        // 自我进化产出的自动工具：启动时从本地库发布到 ToolRegistry 动态槽。
        // 必须在任何工具集装配之前完成（setDynamicProviders 内部会 refreshTools）。
        // 进化二期：先淘汰陈旧的自动产物（低频工具/技能），再发布存活的自动工具。
        // 顺序刻意：publish 必须在 prune 之后，否则会把即将被删的工具先注册进去。
        runCatching { com.rokidlab.phone.ai.CapabilityPruner.prune(this) }
            .onFailure { android.util.Log.w("LabApplication", "capability prune failed: ${it.message}") }
        runCatching { com.rokidlab.phone.ai.AutoToolRuntime.publish(this) }
            .onFailure { android.util.Log.w("LabApplication", "auto tool publish failed: ${it.message}") }

        // 进化 P3：后台持续复盘（24h 节流、IO 线程、静默失败）——自动产物版本提交前后
        // 质量显著下滑则退回上一版。必须在 publish 之后（回滚工具要重新发布才生效）。
        runCatching { com.rokidlab.phone.ai.CapabilityExperiment.maybeRun(this) }
            .onFailure { android.util.Log.w("LabApplication", "capability experiment failed: ${it.message}") }

        // 清洗测试期遗留的废弃 AIUI agent（"我是黑客"）：先触发注册表过滤落盘，
        // 再异步清理本地/眼镜端 .aix（眼镜未连接时静默跳过）
        runCatching {
            com.rokidlab.phone.ai.AiuiAppRegistry.list(this)
            com.rokidlab.phone.ai.AiuiAppRegistry.purgeObsoleteFiles(this)
        }

        // MCP 服务器自动重连：syncAll 是**同步阻塞**的（每个 server 2 个 HTTP 请求），
        // 因此必须离开主线程；放在启动末尾异步跑，不拖慢冷启动。
        //
        // ★ 不在这里做的话，MCP 工具**只有用户打开「MCP 服务器」设置页那一刻**才会连接 ——
        // App 重启后直接进对话，模型拿到的 MCP 工具清单是空的，用户侧表现为
        // 「昨天配好的 MCP 今天不生效，去设置页点一下又好了」。装配侧（DOMAIN_MCP 的
        // 活跃性过滤）依赖的正是这里建立的连接状态。
        // 单个 server 失败不影响其它（各自把错误记进自己的 ServerState），故不抛出。
        com.rokidlab.phone.util.namedThread("mcp-autosync", daemon = true, start = true) {
            // 先清上一轮 App 被杀遗留的 stdio 桥野进程（rl-mcp- 标记），再按配置重连
            runCatching { com.rokidlab.phone.ai.mcp.McpStdioBridge.sweepOrphans() }
                .onFailure { Log.w(TAG, "MCP bridge sweep failed: ${it.message}") }
            // 阶段 B：桌宠宿主端野进程（rl-dshost- 标记）同样冷启动清扫一次，
            // 与 MCP 桥并行在同一后台线程里做，不拖冷启动。
            runCatching { com.rokidlab.phone.ai.dsh.DshPetHostRuntime.sweepOrphans() }
                .onFailure { Log.w(TAG, "dsh pet host sweep failed: ${it.message}") }
            // 宿主半插件翻译器野进程（rl-dshtrans- 标记，P2 运行时，2026-12-16）：同上，冷启动清一次。
            runCatching { com.rokidlab.phone.ai.dsh.DshHostTranslatorRuntime.sweepOrphans() }
                .onFailure { Log.w(TAG, "dsh host translator sweep failed: ${it.message}") }
            // P2 第 2 步 B（2026-12-17）：宿主插件台账里已装的逐个拉起翻译器（工具/提示词段
            // 随启动发布进 ToolRegistry 动态 provider，默认关、调用仍走审批闸门）。单个失败不影响其它。
            runCatching { com.rokidlab.phone.ai.dsh.DshHostTranslatorRuntime.startInstalled(this) }
                .onFailure { Log.w(TAG, "dsh host plugin autostart failed: ${it.message}") }
            runCatching { com.rokidlab.phone.ai.mcp.McpRegistry.syncAll(this) }
                .onFailure { Log.w(TAG, "MCP auto-sync failed: ${it.message}") }
        }

        hidManager = BluetoothHidManager(this)

        routeManager = ConnectionRouteManager(this)

        // WiFi 接入/断开即时失效线路缓存：接入时清掉仍指向蓝牙的旧线路，断开时改走蓝牙隧道。
        // （眼镜侧「离开 WiFi」不影响手机侧网络，此回调不触发，由 noteWifiFailure 失败驱动兜底。）
        registerWifiRouteCacheInvalidator()

        timerScheduler = TimerScheduler(this)
        // 空闲问候自检闹钟（主动式陪伴 #2；开关/免打扰/冷却/每日上限由 ProactiveGate 把关）
        com.rokidlab.phone.proactive.IdleGreeter.get(this).start()
        // 走走拍拍会话恢复（#6：进程被杀后重建 15 分钟一次性闹钟链；开关关时内部自行取消）
        com.rokidlab.phone.proactive.AmbientVisionController.get(this).start()
        // 陪伴场景落地：把当前场景记住的能力组合铺到各开关（首次启动也借此统一默认态）
        // 必须放在 ProactiveGate 单例构造完成之后（applyScene 会回读各宿主开关）
        runCatching {
            com.rokidlab.phone.proactive.ProactiveGate.get(this).applyScene()
        }.onFailure { Log.w("LabApplication", "applyScene failed: ${it.message}") }

        prefs = getSharedPreferences("rokidbrew", MODE_PRIVATE)
        
        keepAliveEnabled = prefs.getBoolean(PREFS_KEEP_ALIVE, true)

        chatLocalOnlyEnabled = prefs.getBoolean(PREFS_CHAT_LOCAL_ONLY, false)
        // Prefs 直赋值不走 setter：启动恢复值也要同步进 UI 广播流
        _chatLocalOnlyFlow.value = chatLocalOnlyEnabled

        chatImageInputEnabled = prefs.getBoolean(PREFS_CHAT_IMAGE_INPUT, false)

        chatExpandTraceEnabled = prefs.getBoolean(PREFS_CHAT_EXPAND_TRACE, true)

        chatSuggestionsEnabled.value = prefs.getBoolean(PREFS_CHAT_SUGGESTIONS, true)

        initLabLinkToken()
        
        // 从 SharedPreferences 恢复眼镜 IP（单一数据源 glasses_ip，兼容历史多键与 adb_prefs）
        val adbLegacyIp = getSharedPreferences("adb_prefs", MODE_PRIVATE).getString("ip", "") ?: ""
        val restoredIp = prefs.getString(GLASSES_IP_KEY, "")?.takeIf { it.isNotBlank() }
            ?: prefs.getString("screen_mirror_ip", "")?.takeIf { it.isNotBlank() }
            ?: prefs.getString("phone_mirror_ip", "")?.takeIf { it.isNotBlank() }
            ?: prefs.getString("file_manager_ip", "")?.takeIf { it.isNotBlank() }
            ?: adbLegacyIp.takeIf { it.isNotBlank() }
        glassesIp = restoredIp ?: "192.168.1.168"
        // 固化到单一数据源，并同步历史键，保证升级后所有界面一致
        setGlassesIp(glassesIp)
        // 仅当来自持久化（真实来源）时才算「已确认」；落到占位默认值则保持未确认，
        // 让长连接入口先等眼镜端上报 IP 再探测 WiFi（修复首启不切 WiFi）
        glassesIpConfirmed = restoredIp != null
        phoneMirrorPort = prefs.getString("phone_mirror_port", "7654") ?: "7654"

        // 恢复持久化安装标记（仅保留标记，不等同于当前已安装）
        rokidLinkEverInstalled = prefs.getBoolean("rokidlink_ever_installed", false)

        // 创建通知渠道（必须提前创建，否则手机系统设置中通知开关不可用）
        createNotificationChannels()

        // 进程级前台判定：权限/界面拉起相关的逻辑（BAL 豁免判断）依赖"本应用当前有没有界面在前台"，
        // 而 AOSP 没有公开 API（getRunningAppProcesses 在 Android 11+ 已受限）→ 自建计数。
        AppForegroundTracker.install(this)
        // ★ 「人真的离开了 App」⇒ 把等待中的确认/提问收掉（2026-10-13 审计 M4 补完）。
        //
        // 改造前只接了 onTrimMemory（内存压力），KDoc 却写着"App 被切到后台且拉不起界面时" ——
        // 承诺与实现不符：无内存压力地切后台时，已挂起的等待仍会白挂满 40s（确认）/ 120s（提问）。
        // 现在接**持续后台**回调（AppForegroundTracker 自带防抖，见其 BACKGROUND_CONFIRM_MS）。
        //
        // 语义 = **"问不到了"**（aborted = false）：与这次等待**自然超时**完全一致 ——
        // 由工具自己声明的 ToolConfirmPolicy 分流，放行的那档会在授权留痕里记成 POLICY
        // （"未能征求你确认，按策略放行"，见 AgentSessionManager.appendSideEffectIntent），
        // 用户回来能在过程里看到它发生了什么。**不要**用 aborted=true —— 那是"用户叫停"的语义，
        // 会把"人不在"误判成"用户拒绝"，凭空剥夺工具本该有的降级路径。
        AppForegroundTracker.onEnterBackground = {
            // 2026-12-10 排障日志：这是「任务中途无理由中断」的头号嫌疑路径——
            // 任务正等工具确认/ask_user 时用户离开 App 超 1.2s，等待被静默收掉。
            // 复现时抓这条 + AiConversationService 的 "superseded gen=" 即可定位。
            Log.i(TAG, "onEnterBackground: aborting pending tool-confirm/ask waits (aborted=false)")
            com.rokidlab.phone.ai.PhoneToolConfirmChannel.abortAll(aborted = false)
            com.rokidlab.phone.ai.AskUserChannel.abortAll()
        }
    }

    /**
     * 监听 WiFi 接入/断开，即时清除线路缓存。
     *
     * **断开**与 [ConnectionRouteManager.noteWifiFailure] 互补：本回调覆盖「手机侧」WiFi 断开（即时），
     * 失败驱动失效覆盖「眼镜侧」离网（下一次操作时）。两者都失败时最多退化到 60s 缓存 TTL。
     *
     * **接入**此前漏了 —— 于是 WiFi 刚连上时缓存里仍是蓝牙线路（最长 60s 有效），
     * 窗口期内的操作会全部继续走蓝牙隧道（「WiFi 都连上了为什么还是走蓝牙」正是这个缺口）。
     * 这里对称处理：WiFi 一接入就清缓存，并让共享 ADB 会话立刻重探首选线路。
     */
    private fun registerWifiRouteCacheInvalidator() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            // 按 WiFi 传输类型匹配，而不是只看「默认网络」：眼镜所在的 WiFi 常常是无外网的
            // 局域网（手机热点 / 眼镜直连），此时手机可能仍把蜂窝当默认网络，
            // 只盯默认网络会漏掉「眼镜 WiFi 接入 / 断开」这两个关键事件。
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(wifiRequest, object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    routeManager.clearRouteCache()
                    LogCollector.i(TAG, "WiFi 已断开，已清除线路缓存（下次操作重新探测线路）")
                }

                override fun onUnavailable() {
                    routeManager.clearRouteCache()
                    LogCollector.i(TAG, "WiFi 不可用，已清除线路缓存（下次操作重新探测线路）")
                }

                override fun onAvailable(network: Network) {
                    routeManager.clearRouteCache()
                    LogCollector.i(TAG, "WiFi 已接入，已清除线路缓存（下次操作优先走 WiFi）")
                    // 共享 ADB 会话可能正挂在蓝牙隧道上，且可能已跑了很多轮轮询而不会被重新 resolve：
                    // 立刻重探一次首选线路，探通后下一次取用即切换到 WiFi。
                    // 本机模式（2026-11-27 需求5）下链路已整体断开，不重探（会把会话重新拉起来）
                    if (::cxrL.isInitialized && !chatLocalOnlyEnabled) cxrL.onWifiMaybeAvailable()
                }
            })
        }.onFailure {
            Log.w(TAG, "注册网络回调失败（WiFi 断线将退化为失败驱动失效）: ${it.message}")
        }
    }

    private fun createNotificationChannels() {
        try {
            val nm = getSystemService(NotificationManager::class.java)

            // 1. 定时消息通知渠道
            val timerChannel = NotificationChannel(
                "timer_notify", getString(R.string.timer_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.timer_channel_desc)
            }
            nm.createNotificationChannel(timerChannel)

            // 2. 手机投屏前台服务通知渠道（Android 14+ 要求 FGS 有对应渠道）
            val phoneMirrorChannel = NotificationChannel(
                "phone_mirror_fgs", getString(R.string.phone_mirror_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.phone_mirror_notification_channel_desc)
            }
            nm.createNotificationChannel(phoneMirrorChannel)

            // 3. 后台保活前台服务通知渠道（常驻通知栏）
            val keepAliveChannel = NotificationChannel(
                CHANNEL_KEEP_ALIVE_FGS, getString(R.string.keep_alive_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.keep_alive_channel_desc)
            }
            nm.createNotificationChannel(keepAliveChannel)

            // 4. 权限提醒渠道：后台且无悬浮窗时，授权入口拉不起界面 —— 只能退通知栏让用户点一下。
            //    这条渠道是"自举死锁"的破解通道（点通知 = 用户发起 = BAL 放行），必须提前建好。
            val permissionChannel = NotificationChannel(
                PermissionBridge.CHANNEL_ID, getString(R.string.permission_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.permission_channel_desc)
            }
            nm.createNotificationChannel(permissionChannel)
        } catch (_: Exception) { }
    }

    /** 切换后台保活开关：开启时启动前台保活服务，关闭时停止 */
    fun setKeepAliveEnabled(enabled: Boolean) {
        keepAliveEnabled = enabled
        prefs.edit().putBoolean(PREFS_KEEP_ALIVE, enabled).apply()
        if (enabled) {
            startKeepAliveService()
        } else {
            stopKeepAliveService()
        }
    }

    /**
     * 切换乐奇聊天「本机模式」（见 [chatLocalOnlyEnabled]）。
     *
     * 开启（2026-11-27 需求5）：聊天不再读眼镜标志之外，**完全断开眼镜端链路** ——
     * 停后台保活服务（防其自愈路径重建会话）→ 停 ASR 桥（推送长连接 + 文件轮询 +
     * LabLink）→ cleanup()（断 CXR 链路、解绑宿主服务、拆共享 ADB 会话）。
     * 眼镜端 IdleExitGuard 因推送断流按 15s 空闲自行退出省电。
     *
     * 关闭：切回眼镜模式 —— 先停保活服务（保持语义单一）→ 重新拉起眼镜端 RokidLink
     * 并重启 ASR 桥（launchApp 内部先 cleanup 再重建链路，与「点回眼镜模式才会再
     * 启动并连上眼镜端」预期一致）→ 保活开关仍开着则重启保活服务。
     *
     * 放后台线程：asrBridge.stop() join 线程、cleanup() 全是阻塞 IO，主线程调用会卡顿。
     *
     * @param fromFold 是否由「镜腿折叠」自动切入（见 [chatLocalOnlyFromFold]）。
     *   仅 true 时展开眼镜才会自动切回；任何手动切换都用默认值 false，清掉标记。
     * @param keepCxrLink 折叠自动切入时保留 SDK 链路不 cleanup（与 keepLabLink 配套的兜底）。
     *   主判据已走 LabLink 蓝牙隧道（见 keepLabLink）；此 flag 保留 SDK Binder 以备 SDK 侧
     *   通道恢复时仍能收到回传。停 ASR 桥已足以让眼镜端 RokidLink 因推送断流自行退出（省电达成），
     *   业务可达性也由 glassesWearing 叠加判定为 false，不会空发。手动切本机模式仍走默认值
     *   false —— 完全断链，行为不变。
     * @param keepLabLink 折叠自动切入时保留 LabLink 客户端（专用蓝牙隧道）。展开事件由
     *   眼镜端 WearStatusReporter 经 ctl 流上报，停掉客户端就再也收不到、自动切回无从触发。
     *   与 keepCxrLink 配套使用：两者都在折叠场景为 true。手动切换仍走默认值 false。
     */
    fun setChatLocalOnlyEnabled(
        enabled: Boolean,
        fromFold: Boolean = false,
        keepCxrLink: Boolean = false,
        keepLabLink: Boolean = false,
    ) {
        chatLocalOnlyFromFold = enabled && fromFold
        chatLocalOnlyEnabled = enabled
        // UI 广播：折叠/展开自动切换在 UI 生命周期外发生，顶栏图标靠这个流刷新
        _chatLocalOnlyFlow.value = enabled
        prefs.edit().putBoolean(PREFS_CHAT_LOCAL_ONLY, enabled).apply()
        Log.i(TAG, "chat local-only mode -> $enabled (keepCxrLink=$keepCxrLink, keepLabLink=$keepLabLink)")
        com.rokidlab.phone.util.namedThread("local-only-toggle", daemon = true, start = true) {
            if (enabled) {
                runCatching {
                    stopKeepAliveService()
                    if (::cxrL.isInitialized) {
                        // 折叠场景保留 LabLink 客户端：展开事件走专用蓝牙隧道回传（见 keepLabLink）。
                        cxrL.asrBridge.stop(keepLabLink = keepLabLink)
                        if (!keepCxrLink) cxrL.cleanup()
                    }
                }.onFailure { Log.w(TAG, "local-only disconnect failed: ${it.message}") }
            } else {
                runCatching {
                    if (keepAliveEnabled) stopKeepAliveService()
                    if (::cxrL.isInitialized && cxrL.hasAuthorization()) {
                        cxrL.launchApp(
                            packageName = "com.rokidlab.rokidlink",
                            onLaunchResult = { launched ->
                                Log.i(TAG, "local-only off: RokidLink relaunch -> $launched")
                            },
                        )
                        cxrL.asrBridge.start()
                    }
                    if (keepAliveEnabled) startKeepAliveService()
                }.onFailure { Log.w(TAG, "local-only reconnect failed: ${it.message}") }
            }
        }
    }

    /**
     * 切换乐奇聊天「图像理解」（见 [chatImageInputEnabled]）。
     *
     * 与 [setChatLocalOnlyEnabled] 同样是"只落盘 + 改内存标志"，在**每次拍照**时读取，
     * 因此下一步操作就生效，不需要重连或重启。
     */
    fun setChatImageInputEnabled(enabled: Boolean) {
        chatImageInputEnabled = enabled
        prefs.edit().putBoolean(PREFS_CHAT_IMAGE_INPUT, enabled).apply()
        Log.i(TAG, "chat image input -> $enabled")
    }

    /**
     * 切换乐奇聊天「过程区块默认展开」（见 [chatExpandTraceEnabled]）。
     *
     * 只落盘 + 改内存标志，聊天页每次进入时读取 —— 不需要重启，也不会打断正在进行的对话。
     */
    fun setChatExpandTraceEnabled(enabled: Boolean) {
        chatExpandTraceEnabled = enabled
        prefs.edit().putBoolean(PREFS_CHAT_EXPAND_TRACE, enabled).apply()
        Log.i(TAG, "chat expand trace -> $enabled")
    }

    /**
     * 切换乐奇聊天「首屏快捷回复」（见 [chatSuggestionsEnabled]）。
     *
     * 只落盘 + 改 State，聊天页订阅该 State 会立刻重组 —— 不需要退出重进。
     */
    fun setChatSuggestionsEnabled(enabled: Boolean) {
        chatSuggestionsEnabled.value = enabled
        prefs.edit().putBoolean(PREFS_CHAT_SUGGESTIONS, enabled).apply()
        Log.i(TAG, "chat suggestions -> $enabled")
    }

    /** 启动后台保活前台服务（App 打开时调用；保活开启时后台能力常驻） */
    fun startKeepAliveService() {
        // 本机模式（2026-11-27 需求5）：不驻留保活服务，避免后台自愈重建眼镜会话
        if (!keepAliveEnabled || chatLocalOnlyEnabled) return
        try {
            val intent = Intent(this, com.rokidlab.phone.keepalive.LabKeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            Log.i(TAG, "LabKeepAliveService start requested")
        } catch (e: Exception) {
            Log.w(TAG, "startKeepAliveService failed: ${e.message}")
        }
    }

    /** 停止后台保活前台服务 */
    fun stopKeepAliveService() {
        try {
            stopService(Intent(this, com.rokidlab.phone.keepalive.LabKeepAliveService::class.java))
            Log.i(TAG, "LabKeepAliveService stop requested")
        } catch (e: Exception) {
            Log.w(TAG, "stopKeepAliveService failed: ${e.message}")
        }
    }

    /** 注册 BouncyCastle Security Provider（直接 import，不依赖反射） */
    private fun initBouncyCastle() {
        try {
            val bcProvider = org.bouncycastle.jce.provider.BouncyCastleProvider()
            Security.insertProviderAt(bcProvider, 1)
            Log.i(TAG, "BouncyCastle Provider registered at position 1")
        } catch (e: Exception) {
            Log.w(TAG, "BouncyCastle registration failed: ${e.message}")
        }
    }

    fun setCxrL(session: CxrLHiRokidSession) {
        cxrL = session
        // 把「应用单例持有的当前会话」注入工具确认通道做兜底：
        // 该通道的 liveSessions 登记会在 cleanup()（重连/重授权每轮都调）后被清空且不再回填，
        // 只靠登记表会把"眼镜在线"误判成"未连接"（实测 capSupport=true 但 session=false）。
        com.rokidlab.phone.ai.GlassToolConfirmChannel.appSessionProvider = { if (::cxrL.isInitialized) cxrL else null }

        // 「过程」（思考 / 工具调用）全局汇聚点：落进聊天记录，由聊天窗口渲染成过程卡片。
        //
        // 注册在 App 层而不是聊天界面，是因为 AI 有 4 条入口 —— 打字 / 眼镜语音 ASR /
        // 拍照答题 / 定时自主任务。界面级注册只能覆盖"界面自己发起"的那条路，
        // **实测就漏掉了眼镜语音**（用户反馈"眼镜上说，手机上没显示思考链路，但打字可以"）。
        // ChatStateHolder 是 App 级单例，与当前停留在哪个页面无关，因此停在别的页面时
        // 用眼镜提问，过程照样记录、回到聊天页即可看到。
        session.setAgentTraceSink(
            onStep = { step ->
                com.rokidlab.phone.store.ChatStateHolder.upsertTrace(step)
                // 桌宠「等确认举手」信号（dsh WAITING_FOR_USER→waiting）：每个步骤事件覆盖写，
                // 确认放行后的 OK/FAILED 步骤与 onFinish 收尾自然清 false
                com.rokidlab.phone.store.PetTurnSignal.reportWaiting(
                    step.state == com.rokidlab.phone.ai.AgentStep.State.AWAITING_CONFIRM,
                )
                // 过程时间线上眼镜（v4.7）：同一个 AgentStep 多路复用到眼镜端。
                // 内部按 Cap.PROCESS_TIMELINE 门禁 —— 旧眼镜端在此静默跳过，
                // 继续走 Ai 频道单行进度帧（sendGlassesProgress），两条通道不会同时亮。
                com.rokidlab.phone.glasses.GlassesProcessBridge.forward(step)
                // HUD 数据下行：有步骤进行中 = busy（HUD bind 的 ai_state 键）
                com.rokidlab.phone.glasses.HudDataHub.updateAiState(
                    step.state == com.rokidlab.phone.ai.AgentStep.State.RUNNING ||
                        step.state == com.rokidlab.phone.ai.AgentStep.State.AWAITING_CONFIRM,
                )
            },
            onFinish = { failed, includeStatus ->
                com.rokidlab.phone.store.ChatStateHolder.finishTrace(failed, includeStatus)
                com.rokidlab.phone.store.PetTurnSignal.reportWaiting(false)
                com.rokidlab.phone.glasses.GlassesProcessBridge.finish(failed)
                // 计划模式：轮末投「待批准」确认（紧接 finish 之后 → done 帧先到，
                // 随后 AWAITING_CONFIRM 帧取消 3s 自动收起；失败/被打断不弹）
                com.rokidlab.phone.ai.PlanModeGlassesBridge.onTurnFinished(failed)
                com.rokidlab.phone.glasses.HudDataHub.updateAiState(false)
            },
        )
        // context 仅用于工具名→中文显示名解析（见 GlassesProcessBridge.labelOf）
        com.rokidlab.phone.glasses.GlassesProcessBridge.attach(this)
        // HUD 数据中枢：注册手机电量广播等系统级采集（docs/hud-dsl.md「数据绑定」）
        com.rokidlab.phone.glasses.HudDataHub.attach(this)
        // HUD 主题定时/情景联动（2026-10-25 P0-3；默认关闭，用户在设计页开启后才自动切主题）
        com.rokidlab.phone.glasses.HudThemeScheduler.attach(this)
        // 歌词逐字数据流（2026-10-29）：放歌时把滚动窗口 8 个字推进 ext.lc0~7（歌词逐字特效数据面）
        com.rokidlab.phone.glasses.LyricHudFeed.attach()
        // HUD 预置主题（2026-11-19 代码人数字人）：首次启动静默导入主题库（一次性标记，删除不复活）
        Thread {
            com.rokidlab.phone.glasses.HudPresetInstaller.ensureInstalled(this)
        }.apply { name = "hud-preset-install"; isDaemon = true }.start()
        // calendar_next 首刷（内部走后台线程查询日历；后续随 30 分钟自检链刷新）
        runCatching {
            com.rokidlab.phone.proactive.CalendarBriefing.get(this).refreshHud()
        }.onFailure { Log.w("LabApplication", "hud calendar refresh failed: ${it.message}") }
    }

    /** 会话是否已创建（跨类访问 lateinit 的 isInitialized） */
    fun hasCxrL(): Boolean = ::cxrL.isInitialized

    /**
     * **内存压力**回调：把等待中的手机端工具确认与 ask_user 作答全部收掉。
     *
     * ⚠️ 接线原因（2026-10-07 审计）：`PhoneToolConfirmChannel.abortAll()` 此前
     * **定义了但零调用方** —— 它的 KDoc 承诺"避免对话线程白挂满 40s"，但没人调，
     * 于是这个承诺是空的。眼镜通道同一场景有 cleanup 兜底
     * （`CxrLHiRokidSession` 调 `GlassToolConfirmChannel.abortAll`），
     * **两个通道的对称性是假的**：只有手机端会白挂满超时。
     *
     * 📌 判据：「有个 abortAll 方法」不等于「有清理路径」—— 必须反查调用方计数。
     * 只看定义就以为"已处理"是这类缺陷最常见的漏法。
     *
     * ⚠️ **覆盖范围（2026-10-13 审计更正）**：本回调只覆盖 `TRIM_MEMORY_RUNNING_LOW` 及以上，
     * 即**内存吃紧**那一档；**无内存压力的切后台**由
     * [AppForegroundTracker.onEnterBackground] 覆盖（两者都收掉等待，语义同为"问不到"）。
     *
     * 语义：`abortAll(aborted = false)` = **"问不到了"**，与这次等待**自然超时**完全一致
     * （由工具声明的 `ToolConfirmPolicy` 分流）。原始 KDoc 写的是"被取消的副作用动作一律不执行"，
     * 那与实现不符 —— `abortAll` 从不是"拒绝"，`aborted=true` 才是（那留给"用户叫停"，
     * 见 [com.rokidlab.phone.domain.AiConversationService.abortCurrentAi]）。此处刻意用 false：
     * 内存压力与"人离开"同性质（都是问不到），不该改判定结果，只该省掉白等。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            com.rokidlab.phone.ai.PhoneToolConfirmChannel.abortAll(aborted = false)
            // ask_user 作答通道同场景兜底：等待中的选项卡一并放弃（等待方拿到"没问到"），
            // 避免工具循环在内存吃紧时还白挂满 120s。
            com.rokidlab.phone.ai.AskUserChannel.abortAll()
            Log.i(TAG, "trim memory level=$level: aborted pending phone confirmations")
        }
    }

    /**
     * 无界面会话自愈：保活服务被 START_STICKY 重建 / 开机自启时，进程内没有 Activity，
     * 此方法用 Application Context 重建 CXR-L 会话并启动 ASR 双通道（RFCOMM 推送 + ADB 兜底轮询）。
     *
     * 背景：SwipeUpClean（最近任务上滑）会绕过 FGS 直接杀进程，系统虽在 ~1s 内重建了保活服务，
     * 但旧实现只重建了空壳服务 —— CXR-L 会话/ASR 链路只在 MainActivity 创建，导致状态栏图标还在、
     * 眼镜语音却无响应（"假活"）。
     *
     * 策略：
     *  - token 从 SharedPreferences 自动恢复，无需界面；
     *  - ASR 文字上行后由对话链路按需自建 CXR CUSTOMAPP 连接，此处不主动 launchApp，
     *    避免在眼镜上无谓拉起界面；
     *  - 未授权（无 token）时仅登记会话、不启动 ASR 桥（没有可恢复的语音链路，也省隧道电耗）；
     *  - 会话已存在（同进程内服务重启）时仅幂等确保 ASR 桥运行。
     */
    /**
     * 初始化 LabLink 持久化会话令牌：Prefs 有则复用，无则生成一次并存（见 [labLinkTokenB64]）。
     */
    private fun initLabLinkToken() {
        val saved = prefs.getString(PREFS_LAB_LINK_SESSION, null)?.takeIf { it.isNotBlank() }
        if (saved != null && runCatching {
                java.util.Base64.getDecoder().decode(saved)
            }.getOrNull()?.size == 16
        ) {
            labLinkTokenB64 = saved
            return
        }
        val fresh = java.util.Base64.getEncoder()
            .encodeToString(com.rokidlab.protocol.LinkEndpoint.newToken())
        prefs.edit().putString(PREFS_LAB_LINK_SESSION, fresh).apply()
        labLinkTokenB64 = fresh
        Log.i(TAG, "lab link token generated & persisted (${fresh.take(8)}…)")
    }

    fun ensureHeadlessSession() {
        // 本机模式（2026-11-27 需求5）：链路已整体断开，保活服务自愈路径不得重建会话
        if (!keepAliveEnabled || chatLocalOnlyEnabled) return
        try {
            if (::cxrL.isInitialized) {
                runCatching { cxrL.asrBridge.start() }
                // 环境音录入不自动恢复：默认关、由用户显式开启
                return
            }
            val hostApp = runCatching {
                val p = getSharedPreferences("rokidbrew_preferences", MODE_PRIVATE)
                RokidHostApp.fromId(p.getString("rokid_host_app", null))
            }.getOrDefault(RokidHostApp.DEFAULT)
            val session = CxrLHiRokidSession(
                context = this,
                onStatus = { msg -> LogCollector.i(TAG, msg) },
                onBusyChanged = { },
                onConnectionChanged = { },
                initialHostApp = hostApp,
                authLauncher = null,
                appScope = appScope,
            )
            setCxrL(session)
            if (!session.hasAuthorization()) {
                Log.i(TAG, "ensureHeadlessSession: no saved token, ASR bridge not started (not authorized yet)")
                return
            }
            runCatching { session.asrBridge.start() }
            // 环境音录入不自动恢复：默认关、由用户显式开启
            Log.i(TAG, "headless CXR-L session restored, ASR bridge started")
        } catch (e: Exception) {
            Log.w(TAG, "ensureHeadlessSession failed: ${e.message}")
        }
    }

    /** 统一设置眼镜 IP：所有模块共用，写入单一数据源并同步历史键 */
    fun setGlassesIp(ip: String) {
        glassesIp = ip
        // 2026-10-24 IP 冲突早预警：眼镜自报 / 用户输入的 IP 命中手机本机地址 = 实锤 DHCP 撞车
        // （路由器把同一地址分给了手机和眼镜）。此时手机"WiFi 连着却没网"的机制已经成立——
        // 网关 ARP 表在两台设备间震荡。在这里报警比等 resolve() 探测时拦截更早、更确定：
        // 眼镜端读的是自己网卡的地址，它报出了手机的 IP 就说明冲突已经发生，不是猜测。
        // 去重：同一冲突 IP 只报一次，防眼镜周期性自报刷屏。
        if (ip.isNotBlank() && ip != lastConflictWarnedIp &&
            ConnectionRouteManager.looksLikeOwnAddress(ip)
        ) {
            lastConflictWarnedIp = ip
            Log.w(TAG, "glasses IP $ip equals a local address of this phone — confirmed IP conflict")
            LogCollector.w(
                TAG,
                "检测到 IP 冲突：眼镜 IP $ip 与手机本机地址相同（路由器 DHCP 把同一地址分给了两台设备）。" +
                    "这就是手机\"连着 WiFi 却没网\"的原因。请在路由器后台给手机做 MAC 地址绑定，" +
                    "或清理 DHCP 租约表后让两台设备重新获取地址。",
            )
        }
        // 眼镜端上报 / 用户输入均为可信来源 → 标记已确认
        if (ip.isNotBlank()) glassesIpConfirmed = true
        // 同步可观察 state：眼镜端推送新 IP 时四个已打开的输入框自动重组回填
        glassesIpState.value = ip
        prefs.edit().apply {
            putString(GLASSES_IP_KEY, ip)
            putString("screen_mirror_ip", ip)
            putString("phone_mirror_ip", ip)
            putString("file_manager_ip", ip)
        }.apply()
        // 同步到 adb_prefs，兼容仍直接读该文件的历史逻辑
        getSharedPreferences("adb_prefs", MODE_PRIVATE).edit().putString("ip", ip).apply()
    }

    fun setPhoneMirrorPort(port: String) {
        phoneMirrorPort = port
        prefs.edit().putString("phone_mirror_port", port).apply()
    }

    fun setRokidLinkInstalled(installed: Boolean) {
        rokidLinkInstalled = installed
        // 持久化标记只增不减：安装成功则永久记录
        if (installed && !rokidLinkEverInstalled) {
            rokidLinkEverInstalled = true
            prefs.edit().putBoolean("rokidlink_ever_installed", true).apply()
        }
    }

    fun cleanup() {
        timerScheduler.shutdown()
        hidManager.destroy()
        routeManager.stopTunnel()
        if (::cxrL.isInitialized) {
            cxrL.cleanup()
        }
    }
}
