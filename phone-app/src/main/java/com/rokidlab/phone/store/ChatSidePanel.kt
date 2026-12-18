package com.rokidlab.phone.store

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.AudioAttributes
import android.media.SoundPool
import android.net.Uri
import android.util.Log
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.AgentTaskStore
import com.rokidlab.phone.ai.SkillRegistry
import com.rokidlab.phone.adb.ui.TimerSchedule
import com.rokidlab.phone.adb.ui.TimerTask
import com.rokidlab.phone.ai.dsh.DshPetHostRuntime
import com.rokidlab.phone.ai.dsh.DshPetSkinImporter
import com.rokidlab.phone.ai.dsh.DshSeat
import com.rokidlab.phone.ai.dsh.DshSlotLedger
import com.rokidlab.phone.ai.dsh.PetSkin
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.ai.dsh.SidePanelSection
import com.rokidlab.phone.ai.dsh.SidePanelSectionStore
import com.rokidlab.phone.ai.dsh.Wallpaper
import com.rokidlab.phone.ai.dsh.WallpaperStore
import com.rokidlab.phone.ai.dsh.ThemeProfile
import com.rokidlab.phone.ai.dsh.ThemeStore
import com.rokidlab.phone.design.theme.BrewThemeManager
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewCoral
import com.rokidlab.phone.design.BrewCyan
import com.rokidlab.phone.design.BrewInfo
import com.rokidlab.phone.design.BrewSuccess
import com.rokidlab.phone.design.BrewWarning
import com.rokidlab.phone.design.BrewText
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewPurple
import com.rokidlab.phone.design.BrewShapeStandard
import com.rokidlab.phone.design.BrewTextBright
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 快捷面板（侧边栏）+ 桌宠（2026-11-20）。
 *
 * 2026-11-22 Tab 改版（对齐大厂/dsh 页签心智）：历史/任务/宠物/技能/插件五类内容
 * 各归各页签，不再竖排堆叠（旧布局历史一多就把其它区块顶走）；历史为默认首页
 * （dsh 抽屉心智：侧栏 = 看过去）；无内容的页签不出现（dsh「没有可显示内容时
 * 不出现空页签」同款纪律）；页签行取代旧的区块长按排序。
 *
 * 定位（与 dsh 插件兼容层的关系）：这里做的是 **Lab 原生的呈现层** ——
 * 不是让 dsh 插件的 UI 跑进来（那需要 Cordis 运行时，见 dsh-plugin-compat-design.md），
 * 而是把**已经装进 Lab 的能力**给常驻快捷入口：
 *  - 技能页行点一下 = 把自然语言使用指引填进输入框（与「/」菜单同款语义，复用同一字符串）；
 *  - 插件页卡片可就地运行（client.js 落盘 → WebView 宿主 DshPluginPanel 真实渲染）。
 * 桌宠 = 页内 Compose 组件（**不是**系统悬浮窗，不申请 overlay 权限）：
 * 可拖动、点击唤起快捷面板；AI 忙时换色提示。
 */

/** 快捷面板技能条目（2026-11-22 Tab 改版后面板只承载技能；工具清单已移除）。 */
internal data class SideEntry(
    val title: String,
    val subtitle: String,
)

/** 纯逻辑（单测盯这里）：桌宠拖动边界。 */
internal object SidePanelLogic {
    /**
     * 拖动偏移夹进「全屏任意位置」（2026-11-20 用户要求：桌宠原来锚在右下只许往左/上拖，
     * 下半屏（输入区）拖不过去）。改为以**窗内全局坐标**钳制：
     * [baseX]/[baseY] 是桌宠未拖动时的锚点（窗内坐标），拖后全局位置 coerce 到
     * [0, 屏幕-边长]，再换算回相对锚点的 offset——四边都可达，不跑出屏幕。
     */
    fun clampOffset(
        dx: Float,
        dy: Float,
        baseX: Float,
        baseY: Float,
        screenW: Float,
        screenH: Float,
        petSize: Float,
    ): Pair<Float, Float> {
        if (screenW <= petSize || screenH <= petSize) return 0f to 0f // 屏幕比桌宠还小：不拖
        val gx = (baseX + dx).coerceIn(0f, screenW - petSize)
        val gy = (baseY + dy).coerceIn(0f, screenH - petSize)
        return (gx - baseX) to (gy - baseY)
    }
}

/** 历史对话轮次（侧栏「历史对话」区块的行模型）：index 是消息流下标（= LazyColumn item 下标）。 */
internal data class TurnRef(val index: Int, val preview: String, val time: String)

/** 纯逻辑（单测盯这里）：从消息流抽取用户发言轮次，最近在上。 */
internal object ChatTurns {

    /**
     * 只取用户消息（isUser 且非状态条），preview 单行化截 60 字，倒序最近在上。
     * Lab 是单会话流，没有 dsh 控制台的多会话——这里做的是「轮次跳转」的等价形态。
     */
    fun userTurns(messages: List<ChatMsg>, max: Int = 20): List<TurnRef> =
        messages.withIndex()
            .filter { it.value.isUser && !it.value.isStatus }
            .reversed()
            .take(max)
            .map { (i, m) ->
                val oneLine = m.content.replace(Regex("\\s+"), " ").trim()
                TurnRef(i, oneLine.take(60).ifEmpty { "…" }, m.time)
            }
}

/** 纯逻辑（单测盯这里）：定时任务的调度描述与下次触发换算（返回资源 ID / 分钟数，UI 层本地化）。 */
internal object SidePanelTaskLogic {

    /** 调度描述 = (字符串资源, 格式化参数)，UI 用 stringResource(id, *args) 展开。 */
    fun describeSchedule(s: TimerSchedule): Pair<Int, Array<Any>> = when (s) {
        is TimerSchedule.Interval ->
            R.string.side_task_desc_interval to arrayOf(s.seconds, s.count)
        is TimerSchedule.FixedTime -> {
            val hhmm = String.format("%02d:%02d", s.hour, s.minute)
            if (s.repeatDaily) R.string.side_task_desc_fixed_daily to arrayOf(hhmm)
            else R.string.side_task_desc_fixed_once to arrayOf(hhmm)
        }
        is TimerSchedule.Countdown ->
            R.string.side_task_desc_countdown to arrayOf(s.seconds)
    }

    /** Agent 长任务状态徽标文案资源。 */
    fun statusRes(status: String): Int = when (status) {
        AgentTaskStore.STATUS_RUNNING -> R.string.side_task_status_running
        AgentTaskStore.STATUS_INTERRUPTED -> R.string.side_task_status_interrupted
        AgentTaskStore.STATUS_BUDGET_EXHAUSTED -> R.string.side_task_status_budget
        else -> R.string.side_task_status_running
    }

    /** 下次触发剩余分钟（向上取整；null = 未排程；0 = 已到点/已过，UI 显示「马上」）。 */
    fun nextInMinutes(nextAt: Long, now: Long): Long? {
        if (nextAt <= 0) return null
        val ms = nextAt - now
        return if (ms <= 0) 0L else (ms + 59_999) / 60_000
    }
}

/**
 * 侧栏页签（2026-11-22 大厂/dsh 页签心智改版）：固定顺序、无内容不出现空页签、
 * 历史为默认首页（dsh 抽屉心智：侧栏 = 看过去）。取代旧的 SidePanelOrder
 * 区块堆叠排序（长按标题上移/下移的可发现性太差，堆叠本身也被页签取代）。
 */
internal object SidePanelTabs {
    const val TAB_HISTORY = "history"
    const val TAB_TASKS = "tasks"

    /**
     * 美化页签（2026-11-24 用户拍板）：美化类资产收拢统一切换，内含分项（壁纸/桌宠，
     * 见 ThemeSub）。原「宠物」页签撤下；「插件」页签保留放**功能类**（侧栏信息卡）——
     * 美化与功能分家，用户明确纠正过。
     */
    const val TAB_THEME = "theme"
    const val TAB_SKILLS = "skills"
    const val TAB_PLUGINS = "plugins"

    /** 页签固定顺序（左右滑动扫描的视觉顺序即此序） */
    val ALL = listOf(TAB_HISTORY, TAB_TASKS, TAB_THEME, TAB_SKILLS, TAB_PLUGINS)

    /** 默认首页 = 历史会话 */
    const val DEFAULT = TAB_HISTORY

    /** 页签文案资源。 */
    fun labelRes(key: String): Int = when (key) {
        TAB_HISTORY -> R.string.chat_side_panel_section_history
        TAB_TASKS -> R.string.chat_side_panel_section_tasks
        TAB_THEME -> R.string.chat_side_panel_section_theme
        TAB_SKILLS -> R.string.chat_side_panel_section_skills
        else -> R.string.chat_side_panel_section_plugins
    }

    /** 选中页签因数据变化消失时吸附回第一个可见页签；全空返回 null。 */
    fun snap(selected: String?, visible: List<String>): String? =
        if (selected != null && selected in visible) selected else visible.firstOrNull()
}

/** 组装快捷面板技能条目（Tab 改版后工具清单已移除，只出技能）。文件读取走 IO。 */
internal suspend fun buildSideEntries(ctx: Context): List<SideEntry> = withContext(Dispatchers.IO) {
    runCatching {
        if (SkillRegistry.isEnabled(ctx)) {
            SkillRegistry.listSkills(ctx).filter { it.enabled }
        } else {
            emptyList()
        }
    }.getOrDefault(emptyList())
        .map {
            SideEntry(
                it.name,
                it.description.ifBlank { ctx.getString(R.string.chat_side_panel_skill_no_desc) },
            )
        }
}

/**
 * 快捷面板：全屏 Dialog 承载（不往聊天页布局树里塞大浮层；Dialog 是项目里会话列表等
 * 已验证的同款模式），左侧面板 + 半透明遮罩点按关闭。
 *
 * 2026-11-21 对齐 dsh 控制台侧栏：面板自左滑入 + 遮罩淡入；插件区块若有落盘的
 * web 客户端（clientPath），点「运行」就地切到 WebView 宿主（DshPluginPanel），
 * 真实运行插件面板——不再只是静态信息卡。
 */
@Composable
internal fun ChatSidePanel(
    visible: Boolean,
    onDismiss: () -> Unit,
    /** 点技能行：把使用指引填进输入框并关面板 */
    onUseSkill: (String) -> Unit,
    /** 底部管理入口（2026-11-24 用户拍板）：关面板并**直接进插件中心**（不再套壳设置页） */
    onOpenPluginCenter: () -> Unit,
    /** 全部会话（含历史）：ChatScreen 侧直传 ChatStateHolder 的可观察列表 */
    sessions: List<ChatSessionMeta> = emptyList(),
    /** 用户分组（历史页按它分节展示） */
    groups: List<ChatGroupMeta> = emptyList(),
    /** 当前会话 id（历史页高亮） */
    currentSessionId: String = "",
    /** 当前会话标题（版头副标展示；空串 = 不显示副标） */
    currentSessionTitle: String = "",
    /** 点历史会话：切换到该会话（外层收起面板） */
    onSwitchSession: (String) -> Unit = {},
) {
    val ctx = LocalContext.current
    var entries by remember { mutableStateOf<List<SideEntry>>(emptyList()) }
    // 侧栏区块（2026-11-20 数据桥）：dsh 侧栏插件提取的信息卡（落盘）+ 原生 provider 登记
    var sections by remember { mutableStateOf<List<SidePanelSection>>(emptyList()) }
    // 任务区块（2026-11-22 对齐 dsh）：Agent 长任务快照 + 定时任务清单
    var taskCard by remember { mutableStateOf<AgentTaskStore.TaskCard?>(null) }
    var timerTasks by remember { mutableStateOf<List<TimerTask>>(emptyList()) }
    // 宠物目录（petdex 轻量版 2026-11-22）：已导入皮肤清单，点击切换激活形象
    var petSkins by remember { mutableStateOf<List<PetSkin>>(emptyList()) }
    // 美化页签（2026-11-24）：壁纸清单（上下分组布局，壁纸组在上、桌宠组在下）
    var wallpapers by remember { mutableStateOf<List<Wallpaper>>(emptyList()) }
    // 美化页签（2026-11-24 配色通道）：第三方配色主题清单（CSS 变量映射的 Lab 色板）
    var themes by remember { mutableStateOf<List<ThemeProfile>>(emptyList()) }
    // 正在运行的插件（非空 = 面板内容切到 WebView 宿主）
    var runningSection by remember { mutableStateOf<SidePanelSection?>(null) }
    // 正在查看配置的插件（2026-12-15）：非空 = 面板内容切到插件配置页（settings.* 槽）
    var configSection by remember { mutableStateOf<SidePanelSection?>(null) }
    // 主题/桌宠配置页（2026-12-15）：非空 = 面板内容切到对应配置页（主题自带 client / 桌宠配置节）
    var configTheme by remember { mutableStateOf<ThemeProfile?>(null) }
    var configPet by remember { mutableStateOf<PetSkin?>(null) }
    val scope = rememberCoroutineScope()
    // 撤销式删除（dsh-Go 同款语义，2026-11-22）：点 × 先从列表隐藏 + 底部撤销条 4s 倒计时，
    // 超时才真正落盘删除；App 离开前台（ON_STOP）立即 commit。一次只挂起一个待删项。
    var pendingRemoval by remember { mutableStateOf<SidePanelSection?>(null) }
    val undoProgress = remember { Animatable(1f) }
    fun commitRemoval(target: SidePanelSection?) {
        val t = target ?: return
        pendingRemoval = null
        scope.launch {
            withContext(Dispatchers.IO) {
                // commit 前重读校验：区块仍是落盘可删项（installedAt > 0），防运行期串台
                if (SidePanelSectionStore.list(ctx).any { it.id == t.id && it.installedAt > 0 }) {
                    SidePanelSectionStore.remove(ctx, t.id)
                }
            }
            sections = withContext(Dispatchers.IO) { SidePanelSectionStore.list(ctx) }
        }
    }
    // 4s 倒计时：进度条线性走完即 commit
    LaunchedEffect(pendingRemoval?.id) {
        val target = pendingRemoval ?: return@LaunchedEffect
        undoProgress.snapTo(1f)
        launch { undoProgress.animateTo(0f, tween(4000, easing = LinearEasing)) }
        delay(4000)
        commitRemoval(target)
    }
    // App 离开前台立即 commit（dsh-Go 同款：撤销窗不跨前台生命周期存活）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) commitRemoval(pendingRemoval)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(visible) {
        if (visible) {
            entries = buildSideEntries(ctx)
            sections = withContext(Dispatchers.IO) { SidePanelSectionStore.list(ctx) }
            taskCard = withContext(Dispatchers.IO) { AgentTaskStore.readCard(ctx, ChatStateHolder.currentSessionId) }
            timerTasks = withContext(Dispatchers.IO) {
                runCatching {
                    (ctx.applicationContext as LabApplication).timerScheduler.tasks.toList()
                }.getOrDefault(emptyList())
            }
            petSkins = withContext(Dispatchers.IO) {
                runCatching { PetSkinStore.list(ctx) }.getOrDefault(emptyList())
            }
            wallpapers = withContext(Dispatchers.IO) {
                runCatching { WallpaperStore.list(ctx) }.getOrDefault(emptyList())
            }
            themes = withContext(Dispatchers.IO) {
                runCatching { ThemeStore.list(ctx) }.getOrDefault(emptyList())
            }
        } else {
            runningSection = null
            configSection = null
            configTheme = null
            configPet = null
        }
    }
    if (!visible) return
    // 系统返回键：插件面板运行/配置中先退回区块列表（手机手势导航的等价交互）
    BackHandler(
        enabled = runningSection != null || configSection != null ||
            configTheme != null || configPet != null,
    ) {
        when {
            runningSection != null -> runningSection = null
            configSection != null -> configSection = null
            configTheme != null -> configTheme = null
            else -> configPet = null
        }
    }
    // 侧栏页签（2026-11-22 Tab 改版）：历史默认首页；数据变化后选中页签消失时吸附回退
    var tab by remember { mutableStateOf(SidePanelTabs.DEFAULT) }
    var showNewChatConfirm by remember { mutableStateOf(false) }
    // 出入场：面板自**左**滑入 + 遮罩淡入（2026-11-22 用户确认侧栏在左；手势仍是全页右滑）
    val slide = remember { Animatable(-1f) }
    val scrim = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        launch { slide.animateTo(0f, tween(240, easing = FastOutSlowInEasing)) }
        launch { scrim.animateTo(1f, tween(240, easing = FastOutSlowInEasing)) }
    }
    // 收回动画（2026-11-23）：既然是弹出的就应收回——方向与滑出严格相反
    // （滑出=从左边缘向右展开，收回=向左退回同一条边缘）。
    // 🐛 2026-11-23 六改修真 bug：此前 onDismiss() 直接跟在两个 launch 后同步执行——
    // launch 只创建子协程不等待完成，onDismiss 瞬间卸载 Dialog、动画协程被连带取消，
    // 收回动画从未真正播出（真机三连帧实证：点击遮罩 150ms 后面板已整块消失）。
    // 必须 join 两个动画 Job 走完再卸载。
    var closing by remember { mutableStateOf(false) }
    fun closePanel() {
        if (closing) return
        closing = true
        scope.launch {
            val slideJob = launch { slide.animateTo(-1f, tween(240, easing = FastOutSlowInEasing)) }
            val scrimJob = launch { scrim.animateTo(0f, tween(240, easing = FastOutSlowInEasing)) }
            slideJob.join()
            scrimJob.join()
            onDismiss()
        }
    }
    // 动作回调（用技能/进设置/切会话）：业务由 ChatScreen 处理，面板不再让
    // ChatScreen 直关（瞬时卸载无动画），改由这里播完收回动画后自关。
    val useSkillClose: (String) -> Unit = {
        onUseSkill(it)
        closePanel()
    }
    // 底部入口（2026-11-24 用户拍板）：直接进插件中心
    val openPluginCenterClose: () -> Unit = {
        onOpenPluginCenter()
        closePanel()
    }
    val switchSessionClose: (String) -> Unit = {
        onSwitchSession(it)
        closePanel()
    }
    Dialog(
        onDismissRequest = { closePanel() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(BrewBg.copy(alpha = 0.55f * scrim.value.coerceIn(0f, 1f)))
                .clickable(onClick = { closePanel() }),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxHeight()
                    .width(300.dp)
                    .offset(x = (slide.value * 300).dp)
                    // 圆角切割正确：clip 必须在 background/border **之前**（此前只有 border
                    // 是圆角、背景是方形 → 左缘出现"圆角线 + 方角背景"的错切，装机截图证实）
                    .clip(RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp))
                    .background(BrewPanel)
                    .border(
                        1.dp, BrewBorder,
                        RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
                    )
                    // 面板本体消费点击（无动作）：否则点面板空白处会透传给遮罩把面板关掉
                    .pointerInput(Unit) { detectTapGestures {} },
            ) {
                // ── 主题版头（2026-11-23 主题改造）：激活主题带包图标时整块替换为
                //    主题版头图（宽 = 屏宽 3/5，Contain），隐藏原头像+品牌字+统计行；
                //    无主题 / 无图标 / 解码失败回落旧版头（原样保留在 else 分支）。
                val activeTheme = themes.firstOrNull { it.id == BrewThemeManager.activeCustomId }
                var themeHeaderBmp by remember(activeTheme?.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
                var themeHeaderFailed by remember(activeTheme?.id) { mutableStateOf(false) }
                LaunchedEffect(activeTheme?.id, activeTheme?.iconPath) {
                    themeHeaderBmp = null
                    themeHeaderFailed = false
                    val p = activeTheme?.iconPath
                    if (p != null) {
                        val b = withContext(Dispatchers.IO) { ThemeStore.decodeIcon(p, 640) }
                        themeHeaderBmp = b
                        if (b == null) themeHeaderFailed = true
                    }
                }
                val themeHeader = themeHeaderBmp
                // ── mark 徽章版头（2026-11-24 多皮肤拆包）：皮肤包的 mark 徽章优先于包图标
                //    ——它才是主题的身份标识（DSH 侧栏 brand 行同位，48px 原始用途 Lab 放大）。
                //    无 markPath / 解码失败回落下方既有链（3/5 版头图 → 旧版头）。
                var markBmp by remember(activeTheme?.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
                LaunchedEffect(activeTheme?.id, activeTheme?.markPath) {
                    markBmp = activeTheme?.markPath?.let { p ->
                        withContext(Dispatchers.IO) {
                            runCatching { ThemeStore.decodeIcon(p, 256) }.getOrNull()
                        }
                    }
                }
                val markBadge = markBmp
                if (markBadge != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // B3（2026-11-24）：品牌 mark seat（官方 sidebar.brand.mark，single 型）。
                        // 插件注册该槽 → 插件渲染面取代 mark 徽章（替换语义，mark 本就是
                        // 可换的识别物：主题包也能换它）；未占位 → 原样显示主题 mark。
                        if (DshSlotLedger.isOccupied(DshSeat.BRAND) &&
                            DshSlotLedger.hasSlot("sidebar.brand.mark")
                        ) {
                            SidebarBrandMarkSeat(modifier = Modifier.size(52.dp))
                        } else {
                            Image(
                                bitmap = markBadge.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.size(52.dp),
                                contentScale = ContentScale.Fit,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            // 品牌字标：主题定义了 brandTitle（kanji）→ 用主题文案；
                            // 否则沿用双色品牌字标（品牌名，工作区规则豁免语言包）
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val brand = activeTheme?.brandTitle
                                if (brand != null) {
                                    Text(
                                        text = brand,
                                        color = BrewTextBright,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 2.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                } else {
                                    Text(
                                        text = "Rokid",
                                        color = BrewCoral,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 4.sp,
                                    )
                                    Text(
                                        text = " Lab",
                                        color = BrewCyan,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 4.sp,
                                    )
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(top = 2.dp),
                            ) {
                                // 主题品牌小标签（label.en，如 UNIT-02）置前，强调色宽字距
                                activeTheme?.brandTag?.let { tag ->
                                    Text(
                                        text = tag,
                                        color = BrewChat,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        letterSpacing = 2.sp,
                                        maxLines = 1,
                                    )
                                    Text(
                                        text = " · ",
                                        color = BrewMuted,
                                        fontSize = 11.sp,
                                    )
                                }
                                if (currentSessionTitle.isNotBlank()) {
                                    Text(
                                        text = currentSessionTitle,
                                        color = BrewChat,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Text(
                                        text = " · ",
                                        color = BrewMuted,
                                        fontSize = 11.sp,
                                    )
                                }
                                Text(
                                    text = stringResource(
                                        R.string.side_header_stats, groups.size, sessions.size,
                                    ),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    style = androidx.compose.ui.text.TextStyle(
                                        fontFeatureSettings = "tnum",
                                    ),
                                )
                            }
                        }
                    }
                } else if (themeHeader != null) {
                    val headerWidthDp = LocalConfiguration.current.screenWidthDp * 3 / 5
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Image(
                            bitmap = themeHeader.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.width(headerWidthDp.dp),
                            contentScale = ContentScale.Fit,
                        )
                    }
                } else if (activeTheme?.iconPath != null && !themeHeaderFailed) {
                    // 主题版头解码中的占位：防止旧版头先渲染、图标就位后再跳变
                    Spacer(
                        Modifier
                            .fillMaxWidth()
                            .height(64.dp),
                    )
                } else {
                // 版头（2026-11-22 四改）：头像=当前激活宠物皮肤（精灵图裁 idle 首帧 /
                // 静态皮肤 idle 图，无皮肤回落 SmartToy）+ 右下角状态点（空闲绿 / 生成中
                // 琥珀，读 DshPetOverlayState.labBusy）；品牌字对齐商店 ModuleHeader 排版
                // （Black 字重 + letterSpacing 4sp + 模块色 BrewChat，20sp 为面板等比缩放）；
                // 副标 = 当前会话名 + 分组/对话统计。关闭走点遮罩/右滑手势，无 ✕。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(contentAlignment = Alignment.BottomEnd) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(19.dp))
                                .background(BrewPanelHi)
                                .border(1.5.dp, BrewChat, RoundedCornerShape(19.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            val skin = PetSkinStore.activeSkin
                            when {
                                // Codex 精灵图：取 idle 行首帧（与桌宠同协议、同图集）
                                skin?.spriteSheetPath != null -> {
                                    val sheet = remember(skin.id) {
                                        decodeSpriteSheet(skin.spriteSheetPath)
                                    }
                                    val face = remember(sheet) {
                                        sheet?.let {
                                            // 图集按列均分取首帧（与 CodexPetView 同款列数推导）
                                            android.graphics.Bitmap.createBitmap(
                                                it, 0, 0, it.width / 8, it.height / 9,
                                            )
                                        }
                                    }
                                    if (face != null) {
                                        Image(
                                            bitmap = face.asImageBitmap(),
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        PetAvatarFallback()
                                    }
                                }
                                // 静态两态皮肤：idle 图（异步解码，失败回落）
                                skin != null -> {
                                    var face by remember(skin.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
                                    LaunchedEffect(skin.id) { face = decodeSkinImage(skin.idlePath) }
                                    val f = face
                                    if (f != null) {
                                        Image(
                                            bitmap = f.asImageBitmap(),
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        PetAvatarFallback()
                                    }
                                }
                                else -> PetAvatarFallback()
                            }
                        }
                        // 状态点：空闲绿 / 生成中琥珀（与桌宠忙碌态同一数据源）
                        Spacer(
                            Modifier
                                .size(10.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(
                                    when (DshPetOverlayState.labBusy) {
                                        true -> BrewWarning
                                        false -> BrewSuccess
                                    },
                                )
                                // 点描边用双层：外圈吃面板底色，视觉与头像分离
                                .border(2.dp, BrewPanel, RoundedCornerShape(5.dp)),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        // 品牌字标：与商店版头同款双色（StoreModule header：Rokid=珊瑚/
                        // Lab=青，Bold + 4sp 字距；36sp→20sp 面板等比缩放）；
                        // 文本为品牌名，工作区规则豁免语言包
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Rokid",
                                color = BrewCoral,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 4.sp,
                            )
                            Text(
                                text = " Lab",
                                color = BrewCyan,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 4.sp,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 2.dp),
                        ) {
                            if (currentSessionTitle.isNotBlank()) {
                                Text(
                                    text = currentSessionTitle,
                                    color = BrewChat,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = " · ",
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                )
                            }
                            Text(
                                text = stringResource(
                                    R.string.side_header_stats, groups.size, sessions.size,
                                ),
                                color = BrewMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                style = androidx.compose.ui.text.TextStyle(
                                    fontFeatureSettings = "tnum",
                                ),
                            )
                        }
                    }
                }
                }
                if (runningSection == null && configSection == null &&
                    configTheme == null && configPet == null) {
                    // 新对话（2026-12-15 方案 A 模块台账）：虚线描边 + 居中青色字，
                    // 与 Lab 的设置卡片 / 描边药丸同一套视觉语言（不再是实心 tint 条）。
                    val newChatShape = RoundedCornerShape(10.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .clip(newChatShape)
                            .drawBehind {
                                val stroke = 1.dp.toPx()
                                drawRoundRect(
                                    color = BrewChat.copy(alpha = 0.7f),
                                    cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                                    style = Stroke(
                                        width = stroke,
                                        pathEffect = PathEffect.dashPathEffect(
                                            floatArrayOf(6.dp.toPx(), 4.dp.toPx()), 0f,
                                        ),
                                    ),
                                )
                            }
                            .clickable { showNewChatConfirm = true }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            tint = BrewChat,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.side_action_new_chat),
                            color = BrewChat,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                        )
                    }
                }
                if (runningSection != null) {
                    // 插件面板运行视图（2026-11-21）：返回条 + WebView 宿主，
                    // 加载落盘的 dsh 插件 client.js 真实渲染插件 UI（零改动运行）
                    val sec = runningSection!!
                    val clientPath = requireNotNull(sec.clientPath) { "runnable section missing clientPath" }
                    SideBackBar(
                        text = stringResource(R.string.dsh_panel_back),
                        onClick = { runningSection = null },
                    )
                    DshPluginWebView(
                        clientPath = clientPath,
                        // 阶段 D：能力声明进沙箱策略（只有 network:egress 才放开出站）
                        capabilities = sec.capabilities,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                } else if (configSection != null) {
                    // 插件配置页（2026-12-15）：对齐 dsh 每个插件都有配置页面——
                    // 点侧栏插件卡进入，WebView 配置模式只渲染插件注册的 settings.* 槽
                    PluginConfigPage(
                        section = configSection!!,
                        onBack = { configSection = null },
                    )
                } else if (configTheme != null) {
                    // 主题配置页（2026-12-15）：主题自带 client.js 的 settings.* 配置页 +
                    // 可映射字段（配色变体/启用开关）实时写回 Lab。
                    // 2026-12-16：同源多皮肤切换（unit）后 header 皮肤名/徽标实时跟随当前激活皮肤；
                    // WebView 的 clientPath 仍钉在进入时那份（不重建页面，避免切皮肤闪断）。
                    val entryTheme = configTheme!!
                    val liveTheme = themes.firstOrNull {
                        it.id == BrewThemeManager.activeCustomId && it.source == entryTheme.source
                    } ?: entryTheme
                    ThemeConfigPage(
                        theme = liveTheme,
                        clientPath = entryTheme.clientPath,
                        onBack = { configTheme = null },
                    )
                } else if (configPet != null) {
                    // 桌宠配置页（2026-12-15）：dsh-pet 等桌宠插件的 settings.section，
                    // 经回环代理连到桌宠宿主读取/保存配置
                    PetConfigPage(
                        skin = configPet!!,
                        onBack = { configPet = null },
                    )
                } else {
                    // 页签内容区（2026-11-22 Tab 改版 / 2026-11-23 三改）：五类内容各归各页；
                    // 2026-11-23 用户拍板：**空页签也要显示**（可发现性优先——用户得知道
                    // 侧栏有什么页），空页显示 side_tab_empty 空态文案。
                    val skills = entries.filter { it.title.isNotBlank() }
                    val visibleTabs = SidePanelTabs.ALL
                    val activeTab = SidePanelTabs.snap(tab, visibleTabs) ?: SidePanelTabs.DEFAULT
                    // 页签行（2026-12-15 方案 A 模块台账）：去掉分段药丸轨道，改下划线页签——
                    // 等宽字 + 选中加粗提亮 + 底部 2.5dp 青色短线 + 行底 1dp 分隔线，
                    // 与 Lab 设置子页的 CAPTION/色条语言一致。
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                            visibleTabs.forEach { key ->
                                val selected = key == activeTab
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                                        .clickable { tab = key }
                                        .padding(top = 8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(
                                        text = stringResource(SidePanelTabs.labelRes(key)),
                                        color = if (selected) BrewTextBright else BrewMuted,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        letterSpacing = 0.3.sp,
                                        maxLines = 1,
                                    )
                                    Spacer(Modifier.height(7.dp))
                                    Box(
                                        modifier = Modifier
                                            .width(22.dp)
                                            .height(2.5.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(if (selected) BrewChat else Color.Transparent),
                                    )
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(BrewBorder),
                        )
                    }
                    val isEmptyTab = when (activeTab) {
                        SidePanelTabs.TAB_HISTORY -> sessions.isEmpty()
                        SidePanelTabs.TAB_TASKS -> taskCard == null && timerTasks.isEmpty()
                        // 美化页签永远出内容：分项子页签常驻（可发现性优先），各分项
                        // 空态在列表内部用 side_tab_empty 提示
                        SidePanelTabs.TAB_THEME -> false
                        SidePanelTabs.TAB_SKILLS -> skills.isEmpty()
                        else -> sections.filter { it.id != pendingRemoval?.id }.isEmpty()
                    }
                    // 历史页分组装配（LazyListScope 不是 Composable 上下文，装配提前到这）。
                    // ★ 2026-12-05 用户反馈「侧栏删会话后标题还是老的，重进才变」：
                    //   原来包了 remember(sessions, groups) —— 但 sessions/groups 是
                    //   SnapshotStateList，**增删改只变内部结构、不变引用**，remember 的
                    //   key 永远相同 → 装配结果永久卡在首帧快照，面板不离开组合就永不刷新。
                    //   改为每次重组直接装配（几个会话的过滤分组，开销可忽略）。
                    val groupedSessions = groupSessionsForPanel(sessions, groups)
                    if (isEmptyTab) {
                        Text(
                            text = stringResource(R.string.side_tab_empty),
                            color = BrewMuted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(16.dp),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            when (activeTab) {
                                SidePanelTabs.TAB_HISTORY -> {
                                    // 历史页（2026-11-22 升级为会话目录）：按用户的分组分节
                                    // + 未分组「默认」区，组内按最后更新时间倒序，当前会话
                                    // 高亮，点击切换会话（此前只列当前会话内的轮次，
                                    // 新建对话后旧对话"消失"——用户反馈）。
                                    groupedSessions.forEach { sec ->
                                        item(key = "hist-g-${sec.id}") {
                                            SideSectionLabel(
                                                text = sec.title.ifEmpty {
                                                    stringResource(R.string.chat_groups_ungrouped)
                                                },
                                            )
                                        }
                                        items(sec.sessions.size, key = { "hist-${sec.sessions[it].id}" }) { i ->
                                            val s = sec.sessions[i]
                                            SessionRow(
                                                meta = s,
                                                current = s.id == currentSessionId,
                                                onClick = { switchSessionClose(s.id) },
                                            )
                                        }
                                    }
                                }
                                SidePanelTabs.TAB_TASKS -> {
                                    item(key = "tasks-head") {
                                        SideSectionLabel(stringResource(R.string.chat_side_panel_section_tasks))
                                    }
                                    // 任务页（对齐 dsh 控制台）：Agent 长任务 + 定时任务；
                                    // 任务卡是全局持久记录（跨会话跟踪），右上角 × 手动清除
                                    taskCard?.let { card ->
                                        item(key = "agent-card") {
                                            // ★ 2e：手动任务级 token 总预算（每次重组读 prefs，
                                            //   设置面板改完回来刷新即生效）
                                            val manualTokenCap = remember(card.tokenSpent) {
                                                ctx.getSharedPreferences("chat_prefs", Context.MODE_PRIVATE)
                                                    .getLong(
                                                        com.rokidlab.phone.glasses.CxrLHiRokidSession
                                                            .Companion.KEY_AI_TASK_TOKEN_CAP,
                                                        0L,
                                                    )
                                            }
                                            AgentTaskCard(
                                                card,
                                                manualTokenCap = manualTokenCap,
                                                onClear = {
                                                    AgentTaskStore.clear(ctx, ChatStateHolder.currentSessionId)
                                                    taskCard = null
                                                },
                                            )
                                        }
                                    }
                                    items(timerTasks.size, key = { "timer-$it" }) { i ->
                                        TimerTaskRow(timerTasks[i])
                                    }
                                }
                                SidePanelTabs.TAB_THEME -> {
                                    // 美化页签（2026-11-24 二改）：**上下分组**布局（壁纸组 / 桌宠组），
                                    // 组标题沿用历史页的分组小标题样式——用户明确不要并列分项页签。
                                    item(key = "group-wallpaper") {
                                        SideSectionLabel(stringResource(R.string.side_theme_sub_wallpaper))
                                    }
                                    // 恢复默认背景（有激活壁纸才出）
                                    if (WallpaperStore.activeWallpaper != null) {
                                        item(key = "wall-default") {
                                            BeautifyRow(
                                                thumb = { Box(Modifier.fillMaxSize().background(BrewBg)) },
                                                name = stringResource(R.string.wallpaper_manage_default),
                                                source = "",
                                                active = false,
                                                onPick = { WallpaperStore.setActive(ctx, null) },
                                            )
                                        }
                                    }
                                    if (wallpapers.isEmpty()) {
                                        item(key = "wall-empty") {
                                            Text(
                                                text = stringResource(R.string.side_theme_empty_wallpaper),
                                                color = BrewMuted,
                                                fontSize = 13.sp,
                                                modifier = Modifier.padding(16.dp),
                                            )
                                        }
                                    } else {
                                        items(wallpapers.size, key = { "wall-${wallpapers[it].id}" }) { i ->
                                            val wall = wallpapers[i]
                                            WallpaperRow(
                                                wall = wall,
                                                active = WallpaperStore.activeWallpaper?.id == wall.id,
                                                onClick = { WallpaperStore.setActive(ctx, wall.id) },
                                                onDelete = {
                                                    WallpaperStore.remove(ctx, wall.id)
                                                    scope.launch {
                                                        wallpapers = withContext(Dispatchers.IO) {
                                                            runCatching { WallpaperStore.list(ctx) }.getOrDefault(emptyList())
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                    item(key = "group-colors") {
                                        SideSectionLabel(
                                            text = stringResource(R.string.side_theme_sub_theme),
                                            modifier = Modifier.padding(top = 8.dp),
                                        )
                                    }
                                    // 默认主题行：点击退出第三方模式回内置冰蓝（一键兜底）
                                    item(key = "theme-default") {
                                        BeautifyRow(
                                            thumb = {
                                                // 内置冰蓝四色（运行时 getter，跟随当前默认色板）
                                                ThemeThumb(listOf(BrewBg, BrewPanel, BrewChat, BrewInfo))
                                            },
                                            name = stringResource(R.string.side_theme_default_colors),
                                            source = "",
                                            active = !BrewThemeManager.isCustom,
                                            onPick = {
                                                // 一整套恢复默认：配色回冰蓝，主题包配套壁纸/立绘一并卸下（自装的保留）
                                                ThemeStore.restoreBundleDefault(ctx)
                                            },
                                        )
                                    }
                                    // 多皮肤拆包合并显示（2026-12-16 用户反馈「主题有两个皮肤，既然加了
                                    // 配置就不用分开显示」）：同一 source 只出一行（激活中的皮肤优先
                                    // 作代表）。皮肤间切换统一走主题配置页的 unit 设置，不再占多行。
                                    // 刻意不 remember：激活代表随 BrewThemeManager.activeCustomId 变化
                                    // （unit 切换后回到本页要立即换代表），分组开销仅几次遍历。
                                    val themeRows = ThemeStore.groupBySource(themes)
                                    if (themeRows.isEmpty()) {
                                        item(key = "theme-empty") {
                                            Text(
                                                text = stringResource(R.string.side_theme_empty_theme),
                                                color = BrewMuted,
                                                fontSize = 13.sp,
                                                modifier = Modifier.padding(16.dp),
                                            )
                                        }
                                    } else {
                                        items(themeRows.size, key = { "theme-${themeRows[it].id}" }) { i ->
                                            val t = themeRows[i]
                                            BeautifyRow(
                                                thumb = {
                                                    // 主题行图标（2026-11-24 用户反馈）：优先 mark 徽章
                                                    // → 包图标 → 色板缩略图回落
                                                    ThemeIcon(t)
                                                },
                                                name = t.name,
                                                source = t.source,
                                                active = BrewThemeManager.isCustom && BrewThemeManager.activeCustomId == t.id,
                                                onPick = {
                                                    // 一整套激活（2026-11-24 用户拍板）：配色 + 配套壁纸/立绘一起生效
                                                    ThemeStore.activateBundle(ctx, t)
                                                },
                                                onConfigure = (t.clientPath?.takeIf { File(it).isFile })
                                                    ?.let { { configTheme = t } },
                                                onDelete = {
                                                    // 联动删除：主题目录 + 配套壁纸/立绘（hidden 按 id、旧版散落按 source）一并清掉
                                                    scope.launch {
                                                        withContext(Dispatchers.IO) {
                                                            runCatching { ThemeStore.removeBundle(ctx, t) }
                                                        }
                                                        themes = withContext(Dispatchers.IO) {
                                                            runCatching { ThemeStore.list(ctx) }.getOrDefault(emptyList())
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                    item(key = "group-pet") {
                                        SideSectionLabel(
                                            text = stringResource(R.string.side_theme_sub_pet),
                                            modifier = Modifier.padding(top = 8.dp),
                                        )
                                    }
                                    // 插件桌宠开关（2026-11-22）：开启 = 全屏透明 WebView 跑
                                    // "可点击桌宠"插件（自绘宠物 + 自带点击/拖拽/AI 反应），
                                    // 原生宠物隐藏；关闭 = 回归原生 ChatPet
                                    // 来源显示（2026-12-13 修复）：只认激活皮肤自带的 client.js
                                    // （侧栏插件不再作为桌宠候选，避免生图/翻译插件误启动 WebView）
                                    item(key = "pet-overlay") {
                                        PetOverlaySwitchRow(
                                            enabled = DshPetOverlayState.liveEnabled,
                                            pluginName = PetSkinStore.activeSkin?.jsPath
                                                ?.let { java.io.File(it).parentFile?.name },
                                            onToggle = { DshPetOverlayState.setEnabled(ctx, it) },
                                        )
                                    }
                                    // 宠物目录（petdex 轻量版）：形象清单 + 默认图标兜底，点击切换
                                    item(key = "pet-default") {
                                        BeautifyRow(
                                            thumb = {
                                                Icon(
                                                    imageVector = Icons.Filled.SmartToy,
                                                    contentDescription = null,
                                                    tint = BrewMuted,
                                                    modifier = Modifier.size(28.dp),
                                                )
                                            },
                                            name = stringResource(R.string.side_pet_default),
                                            source = "",
                                            active = PetSkinStore.activeSkin == null,
                                            onPick = { PetSkinStore.setActive(ctx, null) },
                                        )
                                    }
                                    if (petSkins.isEmpty()) {
                                        item(key = "pet-empty") {
                                            Text(
                                                text = stringResource(R.string.side_theme_empty_pet),
                                                color = BrewMuted,
                                                fontSize = 13.sp,
                                                modifier = Modifier.padding(16.dp),
                                            )
                                        }
                                    }
                                    items(petSkins.size, key = { "skin-${petSkins[it].id}" }) { i ->
                                        val skin = petSkins[i]
                                        BeautifyRow(
                                            thumb = { PetSkinThumb(skin) },
                                            name = skin.name,
                                            source = skin.source,
                                            active = PetSkinStore.activeSkin?.id == skin.id,
                                            onPick = { PetSkinStore.setActive(ctx, skin.id) },
                                            onConfigure = (skin.jsPath?.takeIf { File(it).isFile })
                                                ?.let { { configPet = skin } },
                                            onDelete = {
                                                DshPetSkinImporter.uninstall(ctx, skin.id)
                                                scope.launch {
                                                    petSkins = withContext(Dispatchers.IO) {
                                                        runCatching { PetSkinStore.list(ctx) }.getOrDefault(emptyList())
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                                SidePanelTabs.TAB_SKILLS -> {
                                    item(key = "skills-head") {
                                        SideSectionLabel(stringResource(R.string.chat_side_panel_section_skills))
                                    }
                                    // 技能页（可点）：点一下 = 使用指引填进输入框
                                    items(skills.size, key = { "skill-${skills[it].title}" }) { i ->
                                        val s = skills[i]
                                        SkillRow(s, onClick = { useSkillClose(s.title) })
                                    }
                                }
                                else -> {
                                    item(key = "plugins-head") {
                                        SideSectionLabel(stringResource(R.string.chat_side_panel_section_plugins))
                                    }
                                    // 插件页：dsh 侧栏插件卡片（可运行的进 WebView 宿主）
                                    // 撤销式删除：pendingRemoval 里的先隐藏，倒计时结束才真删
                                    val visibleSections = sections.filter { it.id != pendingRemoval?.id }
                                    items(visibleSections.size, key = { "sec-${visibleSections[it].id}" }) { i ->
                                        val sec = visibleSections[i]
                                        PluginCard(
                                            section = sec,
                                            onRemove = {
                                                // 串台保护：一次只挂起一个，换目标先把旧的 commit
                                                val cur = pendingRemoval
                                                if (cur != null && cur.id != sec.id) {
                                                    commitRemoval(cur)
                                                }
                                                pendingRemoval = sec
                                            },
                                            onRun = { runningSection = sec },
                                            onConfigure = { configSection = sec },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                // 新对话确认：开新会话（生成中被门禁拦截为静默 no-op），当前会话保留在记录里
                if (showNewChatConfirm) {
                    AlertDialog(
                        onDismissRequest = { showNewChatConfirm = false },
                        title = { Text(stringResource(R.string.side_new_chat_confirm_title), color = BrewTextBright) },
                        text = { Text(stringResource(R.string.side_new_chat_confirm_msg), color = BrewText) },
                        confirmButton = {
                            TextButton(onClick = {
                                showNewChatConfirm = false
                                ChatStateHolder.newSession()
                                closePanel()
                            }) { Text(stringResource(R.string.side_new_chat_confirm_ok), color = BrewChat) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showNewChatConfirm = false }) {
                                Text(stringResource(R.string.side_new_chat_confirm_cancel), color = BrewMuted)
                            }
                        },
                        containerColor = BrewPanel,
                    )
                }
                // 撤销条（dsh-Go 同款）：待删区块 4s 倒计时，点撤销恢复显示（未真删）
                pendingRemoval?.let { target ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(BrewBg.copy(alpha = 0.55f))
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(R.string.side_section_removed, target.title),
                                color = BrewText,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { pendingRemoval = null }) {
                                Text(
                                    text = stringResource(R.string.side_section_undo),
                                    color = BrewInfo,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                        LinearProgressIndicator(
                            progress = { undoProgress.value },
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = BrewInfo,
                            trackColor = BrewBorder,
                        )
                    }
                }
                // 底部管理入口
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(BrewBg.copy(alpha = 0.35f))
                        .clickable { openPluginCenterClose() }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Extension,
                        contentDescription = null,
                        tint = BrewChat,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.chat_side_panel_manage),
                        color = BrewChat,
                        fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

/**
 * dsh 插件卡（2026-12-15 方案 A「模块台账」重设计）：
 * 12dp 描边台账卡——34dp 着色图标盒 + 标题/来源 + 一行简介 + 右上 ×；
 * 底部操作行左缩进对齐标题：描边药丸「配置」+ 实心药丸「运行插件面板」
 * （clientPath 非空即 client.js 已落盘才出，进 WebView 宿主真实运行）。
 * 卡片本体不整卡点击：配置与运行各走显式药丸入口（配置页内容归插件自己）。
 */
@Composable
private fun PluginCard(
    section: SidePanelSection,
    onRemove: () -> Unit,
    onRun: () -> Unit,
    onConfigure: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val cardShape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(BrewBg)
            .border(1.dp, BrewBorder, cardShape)
            .padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(BrewInfo.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Extension, contentDescription = null, tint = BrewInfo, modifier = Modifier.size(17.dp))
            }
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = section.title,
                        color = BrewTextBright,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    section.source?.let { src ->
                        Text(
                            text = src,
                            color = BrewMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
                section.lines.firstOrNull { it.isNotBlank() }?.let { brief ->
                    Text(
                        text = brief,
                        color = BrewMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            if (section.installedAt > 0) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onRemove),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.chat_side_panel_remove_section),
                        tint = BrewMuted,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        // 操作行：左缩进 43dp = 图标盒 34dp + 间距 9dp，与标题左缘对齐
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 43.dp, top = 9.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .border(1.dp, BrewInfo.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                    .clickable(onClick = onConfigure)
                    .padding(horizontal = 10.dp, vertical = 3.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = null,
                    tint = BrewInfo,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.dsh_plugin_config_action),
                    color = BrewInfo,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp,
                )
            }
            // 可运行入口（2026-11-21）：client.js 已落盘 → WebView 宿主内真实运行插件面板
            section.clientPath?.let { path ->
                if (File(path).isFile) {
                    Spacer(Modifier.width(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(BrewInfo)
                            .clickable(onClick = onRun)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = BrewBg,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.dsh_panel_run),
                            color = BrewBg,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                        )
                    }
                }
            }
        }
        section.homepage?.let { hp ->
            Text(
                text = stringResource(R.string.dsh_side_open_homepage),
                color = BrewInfo,
                fontSize = 11.sp,
                modifier = Modifier
                    .padding(start = 43.dp, top = 6.dp)
                    .clickable {
                        runCatching {
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(hp)))
                        }
                    },
            )
        }
    }
}

/**
 * 插件配置页（2026-12-15，对齐 dsh 的插件包详情/配置页）：
 * dsh 的插件配置页 = 插件自己注册的 settings.section（label 与内容全归插件，
 * SettingsSectionView 只传 { close }）；Plugins 页包详情页在「返回条 + 标题/版本签/
 * 包名/描述」头部下内嵌该 view（PluginManagerPage.tsx）。
 * Lab 侧栏适配：头部用本插件自己的标题/版本签/包名/简介；主体 WebView 配置模式
 * （?mode=config）只渲染该插件的 settings.section（旧协议回落 settings.* 卡片），
 * 未注册配置节时宿主显示本地化空态。未落盘 client.js 的信息卡插件只显示空态说明。
 */
@Composable
private fun PluginConfigPage(section: SidePanelSection, onBack: () -> Unit) {
    DshConfigPage(
        title = section.title,
        caption = stringResource(R.string.dsh_plugin_config),
        accent = BrewInfo,
        source = section.source,
        brief = section.lines.firstOrNull { it.isNotBlank() },
        clientPath = section.clientPath,
        capabilities = section.capabilities,
        emptyText = stringResource(R.string.dsh_plugin_config_empty),
        onBack = onBack,
    )
}

/**
 * 主题配置页（2026-12-15 / 2026-12-16 补 unit）：主题自带 client.js 自己的 settings.* 配置页；
 * 同时把 Lab 可承载的字段映射生效——`palette` 切配色变体（导入时静态提取的变体色板），
 * `enabled` 当主题开关，`unit`（如 EVA 主题 01/02 皮肤）切到同源拆包的对应皮肤档案并整套激活。
 * 其余字段（水印/玻璃/音频/cinematic 等）Lab 无对应承载面，如实忽略。
 */
@Composable
private fun ThemeConfigPage(theme: ThemeProfile, clientPath: String?, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    DshConfigPage(
        title = theme.name,
        caption = stringResource(R.string.dsh_theme_config_caption),
        accent = BrewPurple,
        source = theme.source,
        brief = null,
        clientPath = clientPath,
        capabilities = theme.capabilities,
        hint = stringResource(
            if (theme.palettes.isNotEmpty()) R.string.dsh_theme_config_hint
            else R.string.dsh_theme_config_hint_none,
        ),
        emptyText = stringResource(R.string.dsh_plugin_config_empty),
        onSettingChanged = { _, field, valueJson ->
            val value = parseConfigSettingValue(valueJson)
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching { ThemeStore.applyConfigField(ctx, theme.id, field, value) }
                }
            }
        },
        onBack = onBack,
    )
}

/**
 * 桌宠配置页（2026-12-15）：dsh-pet 等桌宠插件注册的 settings.section。
 * 配置数据存在桌宠自己的宿主里 → 先确保宿主已启动拿端口，WebView 经回环代理读写。
 */
@Composable
private fun PetConfigPage(skin: PetSkin, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val appCtx = ctx.applicationContext
    var proxyPort by remember(skin.id) { mutableStateOf<Int?>(DshPetHostRuntime.portOf(skin.id)) }
    var hostChecked by remember(skin.id) { mutableStateOf(proxyPort != null) }
    LaunchedEffect(skin.id) {
        if (!hostChecked) {
            proxyPort = withContext(Dispatchers.IO) {
                runCatching { DshPetHostRuntime.ensureStarted(ctx, skin.id).getOrNull() }.getOrNull()
            }
            hostChecked = true
        }
    }
    DisposableEffect(skin.id) {
        onDispose {
            // 配置页只为看配置临时拉起宿主：关闭时若该皮肤未在作为桌宠运行则停掉
            if (PetSkinStore.activeSkin?.id != skin.id) {
                runCatching { DshPetHostRuntime.stop(appCtx, skin.id) }
            }
        }
    }
    DshConfigPage(
        title = skin.name,
        caption = stringResource(R.string.dsh_pet_config_caption),
        accent = BrewChat,
        source = skin.source,
        brief = null,
        clientPath = skin.jsPath,
        capabilities = skin.capabilities,
        proxyPort = proxyPort,
        waitingText = if (!hostChecked) stringResource(R.string.dsh_pet_config_loading) else null,
        emptyText = stringResource(R.string.dsh_pet_config_empty),
        onBack = onBack,
    )
}

/**
 * 侧栏分节标签（2026-12-15 方案 A「模块台账」）：大写 + 2.5sp 字间距的 10sp 粗体小标，
 * 历史分组 / 任务 / 美化三分组 / 技能 / 插件各页共用同一体例。
 */
@Composable
private fun SideSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        color = BrewMuted,
        fontSize = 10.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 2.5.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(start = 4.dp, top = 10.dp, bottom = 2.dp),
    )
}

/** 侧栏子页返回条（2026-12-15 方案 A）：左箭头 + 青色等宽粗体文案，统一配置页/运行页返回。 */
@Composable
private fun SideBackBar(text: String, onClick: () -> Unit, tint: Color = BrewChat) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
            contentDescription = text,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = text,
            color = tint,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.3.sp,
        )
    }
}

/**
 * 配置页公共骨架（插件 / 主题 / 桌宠共用；2026-12-15 方案 A「模块台账」重设计）：
 * 返回条 + 迷你 ModuleHeader（大写 caption → 模块色大标题 → 3dp 色条 → 版本 chip/包名）
 * + 简介/提示 + 配置内容（WebView 注入 Lab 当前色板令牌）。
 */
@Composable
private fun DshConfigPage(
    title: String,
    caption: String,
    accent: Color,
    source: String?,
    brief: String?,
    clientPath: String?,
    capabilities: List<String>,
    emptyText: String,
    onBack: () -> Unit,
    hint: String? = null,
    proxyPort: Int? = null,
    waitingText: String? = null,
    onSettingChanged: ((String, String, String?) -> Unit)? = null,
) {
    val at = source?.lastIndexOf('@') ?: -1
    val pkgName = if (source != null) (if (at > 0) source.substring(0, at) else source) else null
    val version = if (source != null && at > 0) source.substring(at + 1) else null
    Column(modifier = Modifier.fillMaxSize()) {
        SideBackBar(text = stringResource(R.string.dsh_panel_back), onClick = onBack)
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text(
                text = caption.uppercase(),
                color = BrewMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = title,
                color = accent,
                fontSize = 21.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 2.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
            Box(
                modifier = Modifier
                    .padding(top = 7.dp)
                    .width(36.dp)
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accent),
            )
            if (!version.isNullOrBlank() || !pkgName.isNullOrBlank()) {
                Row(
                    modifier = Modifier.padding(top = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!version.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.dsh_plugin_version_tag, version),
                            color = accent,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                                .padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                        if (!pkgName.isNullOrBlank()) Spacer(Modifier.width(8.dp))
                    }
                    if (!pkgName.isNullOrBlank()) {
                        Text(
                            text = pkgName,
                            color = BrewMuted,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            brief?.let {
                Text(
                    text = it,
                    color = BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            hint?.let {
                Text(
                    text = it,
                    color = BrewMuted,
                    fontSize = 10.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            waitingText != null -> Text(
                text = waitingText,
                color = BrewMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(16.dp),
            )
            clientPath != null && File(clientPath).isFile -> DshPluginWebView(
                clientPath = clientPath,
                capabilities = capabilities,
                configMode = true,
                onCloseRequest = onBack,
                proxyPort = proxyPort,
                onSettingChanged = onSettingChanged,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
            else -> Text(
                text = emptyText,
                color = BrewMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

/** 解出 settingsScope 写入的 JSON 字面值（字符串/布尔/数字统一成字符串；删除为 null）。 */
private fun parseConfigSettingValue(json: String?): String? {
    if (json == null) return null
    return runCatching {
        when (val v = JSONObject("{\"v\":$json}").opt("v")) {
            null, JSONObject.NULL -> null
            is String -> v
            else -> v.toString()
        }
    }.getOrNull()
}

/** 技能行（2026-12-15 方案 A）：12dp 描边台账卡——标题 13sp 粗体 + 副文本 11sp，整卡可点。 */
@Composable
private fun SkillRow(entry: SideEntry, onClick: () -> Unit) {
    val rowShape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(BrewBg)
            .border(1.dp, BrewBorder, rowShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = entry.title,
            color = BrewTextBright,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = entry.subtitle,
            color = BrewMuted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp),
        )
    }
}

/** 插件桌宠开关行（2026-11-22；2026-12-15 改为方案 A 台账卡）：副文本显示当前运行的插件名。 */
@Composable
private fun PetOverlaySwitchRow(enabled: Boolean, pluginName: String?, onToggle: (Boolean) -> Unit) {
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(BrewBg)
            .border(1.dp, BrewBorder, rowShape)
            .clickable { onToggle(!enabled) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.side_pet_overlay),
                color = BrewTextBright,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = pluginName?.let { stringResource(R.string.side_pet_overlay_hint, it) }
                    ?: stringResource(R.string.side_pet_overlay_none),
                color = BrewMuted,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 与设置页同款 Brew 配色开关（2026-11-22 用户反馈样式不一致）
        androidx.compose.material3.Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            colors = androidx.compose.material3.SwitchDefaults.colors(
                checkedTrackColor = BrewChat,
                uncheckedTrackColor = BrewPanelHi,
                checkedThumbColor = BrewBg,
                uncheckedThumbColor = BrewMuted,
            ),
        )
    }
}

/** 侧栏台账行方形图标按钮（2026-12-15 方案 A）：26dp / 圆角 8dp / 1dp 描边，配置与删除共用。 */
@Composable
internal fun SideIconActionButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    borderColor: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(14.dp),
        )
    }
}

/**
 * 美化行通用容器（2026-12-15 方案 A「模块台账」重设计）：壁纸/主题/桌宠三组与默认行共用。
 * 12dp 描边台账卡 + 激活态左侧 3dp BrewChat 竖条 + 44dp 缩略图 + 名称/ACTIVE 描边胶囊
 * + 右侧方形图标按钮（⚙ 配置 / × 删除，替换旧版大字文本按钮）。
 */
@Composable
private fun BeautifyRow(
    thumb: @Composable () -> Unit,
    name: String,
    source: String,
    active: Boolean,
    onPick: () -> Unit,
    onDelete: (() -> Unit)? = null,
    /** 配置入口（主题/桌宠自带配置页）；null = 该项没有可打开配置页 */
    onConfigure: (() -> Unit)? = null,
) {
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(BrewBg)
            .drawBehind {
                if (active) {
                    drawRect(color = BrewChat, size = Size(3.dp.toPx(), size.height))
                }
            }
            .border(1.dp, if (active) BrewChat else BrewBorder, rowShape)
            .clickable(onClick = onPick)
            .padding(start = 10.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(BrewPanelHi)
                .border(1.dp, BrewBorder, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) { thumb() }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    color = BrewTextBright,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (active) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.wallpaper_manage_active).uppercase(),
                        color = BrewChat,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.5.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .border(1.dp, BrewChat.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            if (source.isNotEmpty()) {
                Text(
                    text = source,
                    color = BrewMuted,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
        if (onConfigure != null) {
            Spacer(Modifier.width(5.dp))
            SideIconActionButton(
                icon = Icons.Filled.Settings,
                contentDescription = stringResource(R.string.dsh_plugin_config_action),
                tint = BrewInfo,
                borderColor = BrewInfo.copy(alpha = 0.45f),
                onClick = onConfigure,
            )
        }
        if (onDelete != null) {
            Spacer(Modifier.width(5.dp))
            SideIconActionButton(
                icon = Icons.Filled.Close,
                contentDescription = stringResource(R.string.wallpaper_manage_delete),
                tint = BrewCoral,
                borderColor = BrewBorder,
                onClick = onDelete,
            )
        }
    }
}

/**
 * 主题行图标（2026-11-24 用户反馈「各主题用的不是对应图标而是色板」）：
 * mark 徽章（皮肤意象图）→ 包图标 → 色板缩略图三级回落；IO 降采样解码失败静默回落。
 */
@Composable
private fun ThemeIcon(profile: ThemeProfile) {
    var bmp by remember(profile.id, profile.markPath, profile.iconPath) {
        mutableStateOf<android.graphics.Bitmap?>(null)
    }
    LaunchedEffect(profile.id, profile.markPath, profile.iconPath) {
        bmp = withContext(Dispatchers.IO) {
            runCatching {
                (profile.markPath ?: profile.iconPath)?.let { ThemeStore.decodeIcon(it, 128) }
            }.getOrNull()
        }
    }
    val b = bmp
    if (b != null) {
        Image(
            bitmap = b.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )
    } else {
        ThemeThumb(listOf("bg", "panel", "store", "chat").map { parseHexColor(profile.colors[it]) })
    }
}

/** 主题色板缩略图：bg/panel/store/chat 四色 2×2 圆点（缺槽位留 BrewPanelHi 底色）。 */
@Composable
private fun ThemeThumb(colors: List<Color?>) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        colors.chunked(2).forEach { rowColors ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                rowColors.forEach { c ->
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(c ?: BrewPanelHi)
                            .border(0.5.dp, BrewBorder, CircleShape),
                    )
                }
            }
        }
    }
}

/** 桌宠皮肤缩略图：idle 图降采样解码（与 WallpaperRow 同款 128px 折半），失败回落默认图标。
 *  边长 ≤8px 的占位（JS-only 皮肤 1×1 透明 PNG）直接判失败回落 SmartToy。 */
@Composable
private fun PetSkinThumb(skin: PetSkin) {
    var thumb by remember(skin.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(skin.id) {
        thumb = withContext(Dispatchers.IO) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(skin.idlePath, opts)
                if (opts.outWidth <= 0 || opts.outHeight <= 0) return@runCatching null
                if (opts.outWidth <= 8 || opts.outHeight <= 8) return@runCatching null
                var sample = 1
                while (opts.outWidth / (sample * 2) >= 128 && opts.outHeight / (sample * 2) >= 128) sample *= 2
                BitmapFactory.decodeFile(skin.idlePath, BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()
        }
    }
    val t = thumb
    if (t != null) {
        Image(
            bitmap = t.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
    } else {
        Icon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = null,
            tint = BrewMuted,
            modifier = Modifier.size(28.dp),
        )
    }
}

/** #RRGGBB → Compose Color（非法/缺失返回 null，预览跳过该槽位）。 */
private fun parseHexColor(hex: String?): Color? {
    val h = hex?.removePrefix("#") ?: return null
    val v = h.toLongOrNull(16) ?: return null
    return Color(0xFF000000L or (v and 0xFFFFFFL))
}

/** token 数紧凑格式化（2e 侧栏）：≥1 万显示 k 一位小数（去尾 0），否则原数 */
private fun fmtCompactTokens(v: Long): String = when {
    v >= 10_000 -> {
        val k = v / 1000.0
        val s = "%.1f".format(k).removeSuffix(".0")
        "${s}k"
    }
    else -> v.toString()
}

/** Agent 长任务卡片（dsh 卡片风）：goal + 状态徽标 + 计划步骤 + 产物计数；右上角 × 手动清除。 */
@Composable
private fun AgentTaskCard(
    card: AgentTaskStore.TaskCard,
    /** ★ 2e：手动任务级 token 总预算（prefs 读取，0 = 未设置 → 只显示累计不显示刻度） */
    manualTokenCap: Long,
    onClear: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BrewShapeStandard)
            .background(BrewBg.copy(alpha = 0.45f))
            .border(1.dp, BrewBorder, BrewShapeStandard)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = card.goal,
                color = BrewTextBright,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(SidePanelTaskLogic.statusRes(card.status)),
                color = BrewInfo,
                fontSize = 10.sp,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clip(BrewShapeStandard)
                    .background(BrewInfo.copy(alpha = 0.15f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = stringResource(R.string.side_task_clear),
                tint = BrewMuted,
                modifier = Modifier
                    .padding(start = 4.dp)
                    .size(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onClear)
                    .padding(6.dp),
            )
        }
        card.steps.take(5).forEach { (title, mk) ->
            Text(
                text = "$mk $title",
                color = BrewMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (card.artifactCount > 0) {
            Text(
                text = stringResource(R.string.side_task_artifacts, card.artifactCount),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        // ★ 2e（2026-12-01）：任务级 token 消耗——跨多次「继续」的累计（增量口径）。
        //   用户手动设了总预算（manualTokenCap > 0）时显示「X / cap」，否则只显示
        //   累计（派生总闸要读模型窗口，侧栏不掌握该配置，不在这里猜数字）。
        if (card.tokenSpent > 0) {
            Text(
                text = if (manualTokenCap > 0) {
                    stringResource(
                        R.string.side_task_tokens_capped,
                        fmtCompactTokens(card.tokenSpent), fmtCompactTokens(manualTokenCap),
                    )
                } else {
                    stringResource(R.string.side_task_tokens, fmtCompactTokens(card.tokenSpent))
                },
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** 定时任务行（dsh 卡片风）：名称 + 调度描述 + 下次触发时间，只展示（编辑入口在工具页）。 */
@Composable
private fun TimerTaskRow(task: TimerTask) {
    val desc = SidePanelTaskLogic.describeSchedule(task.schedule)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BrewShapeStandard)
            .background(BrewBg.copy(alpha = 0.45f))
            .border(1.dp, BrewBorder, BrewShapeStandard)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = task.name,
            color = BrewTextBright,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(desc.first, *desc.second),
            color = BrewMuted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
        val mins = SidePanelTaskLogic.nextInMinutes(task.nextTriggerAt, System.currentTimeMillis())
        if (mins != null) {
            Text(
                text = stringResource(
                    if (mins > 0) R.string.side_task_next_in else R.string.side_task_next_soon,
                    mins,
                ),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** 历史页分组节（纯装配）：id 空串 = 未分组（UI 用本地化文案渲染标题）。 */
internal data class PanelSessionGroup(val id: String, val title: String, val sessions: List<ChatSessionMeta>)

/**
 * 历史页会话分组（纯 JVM 可测）：分组按存储顺序排列（只保留有会话的），
 * 组内会话按最后更新时间倒序；groupId 指向已删分组的会话归入未分组。
 */
internal fun groupSessionsForPanel(
    sessions: List<ChatSessionMeta>,
    groups: List<ChatGroupMeta>,
): List<PanelSessionGroup> {
    val byGroup = sessions.groupBy { it.groupId }
    val known = groups.map { it.id }.toSet()
    val out = mutableListOf<PanelSessionGroup>()
    groups.forEach { g ->
        val list = byGroup[g.id].orEmpty().sortedByDescending { it.updatedAt }
        if (list.isNotEmpty()) out += PanelSessionGroup(g.id, g.name, list)
    }
    val ungrouped = sessions
        .filter { it.groupId.isEmpty() || it.groupId !in known }
        .sortedByDescending { it.updatedAt }
    if (ungrouped.isNotEmpty()) out += PanelSessionGroup("", "", ungrouped)
    return out
}

/** 历史页会话行：标题（当前会话高亮）+ 摘要 + 时间，点击切换。 */
@Composable
private fun SessionRow(meta: ChatSessionMeta, current: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BrewShapeStandard)
            .background(BrewBg.copy(alpha = 0.45f))
            .border(
                1.dp,
                if (current) BrewChat else BrewBorder,
                BrewShapeStandard,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = meta.title,
                color = if (current) BrewChat else BrewTextBright,
                fontSize = 13.sp,
                fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.preview.isNotBlank()) {
                Text(
                    text = meta.preview,
                    color = BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Text(
            text = panelTime(meta.updatedAt),
            color = BrewMuted,
            fontSize = 10.sp,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** 版头头像回落：无皮肤或素材解码失败时的默认图标。 */
@Composable
private fun PetAvatarFallback() {
    Icon(
        imageVector = Icons.Filled.SmartToy,
        contentDescription = null,
        tint = BrewChat,
        modifier = Modifier.size(20.dp),
    )
}

/** 历史页时间戳展示：本地格式（日期部分非 UI 文案，随系统 locale）。 */
private fun panelTime(ts: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

/**
 * dsh 桌宠设置（desktop-pet 命名空间）的 Lab 侧消费端（2026-11-22 补全）。
 * dshpet 设置卡片经宿主 bridge 落盘到 "dsh_plugin_settings"/"desktop-pet"（JSON 对象），
 * 此前只存不生效——现在宠物渲染直接读这里：缩放/启用/空闲隐藏/启动入睡。
 */
internal object DshPetSettings {
    const val PREFS = "dsh_plugin_settings"
    const val NAMESPACE = "desktop-pet"

    /** 宿主 bridge 需要发变更信号的字段（petId 仅触发重读，Lab 侧暂无目录映射） */
    val WATCHED_FIELDS = setOf("enabled", "petScale", "hideWhenIdle", "startSleeping", "petId")

    /** 解析后的宠物渲染设置（全字段带 dsh 官方默认值） */
    data class Values(
        val enabled: Boolean = true,
        val petScale: Float = 1f,
        val hideWhenIdle: Boolean = false,
        val startSleeping: Boolean = false,
    )

    /** 纯解析（单测盯这里）：JSON 对象串 → Values；任何异常/坏输入回落全默认。 */
    fun parse(json: String?): Values {
        if (json.isNullOrBlank() || json == "null") return Values()
        return runCatching {
            val obj = JSONObject(json)
            Values(
                enabled = obj.optBoolean("enabled", true),
                petScale = obj.optDouble("petScale", 1.0).toFloat().coerceIn(0.5f, 4f),
                hideWhenIdle = obj.optBoolean("hideWhenIdle", false),
                startSleeping = obj.optBoolean("startSleeping", false),
            )
        }.getOrDefault(Values())
    }

    fun read(context: android.content.Context): Values = parse(
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .getString(NAMESPACE, null),
    )
}

/** 桌宠设置变更信号：dshpet 卡片每写一次 desktop-pet 命名空间就 +1，ChatPet 据此重读 prefs。 */
internal object PetSettingsSignal {
    var version by mutableStateOf(0)
    fun bump() { version++ }
}

/** 纯逻辑（单测）：入睡判定——最后一次活动静默超过阈值即睡（dsh sleepAfterMs 默认 60s）。 */
internal object PetSleepLogic {
    const val DEFAULT_SLEEP_AFTER_MS = 60_000L

    fun shouldSleep(lastActivityAt: Long, now: Long, sleepAfterMs: Long = DEFAULT_SLEEP_AFTER_MS): Boolean =
        now - lastActivityAt >= sleepAfterMs
}

/**
 * 桌宠 dsh 行为状态机（2026-11-22，从 dsh-desktop-pet 源码逐字复刻的语义）：
 * dsh 官方映射 STARTING→waving / IDLE→idle / THINKING|WORKING→running / SUCCESS→review /
 * ERROR→failed；瞬态 playTransient 播完回基态（IDLE_PROTECTED 语义）。
 * 纯函数解析（无内部状态），单测盯优先级矩阵。
 */
internal object PetStateMachine {

    /**
     * 姿态解析优先级（对齐 dsh）：拖拽方向跑 > 瞬态（一次性动画）> 等待用户 > 忙碌跑动 > 待机。
     * [transient] 只认 CodexPetAnim 里登记过的合法状态名，未知名忽略（防脏字符串卡死姿态）。
     */
    fun resolve(
        transient: String?,
        dragging: Boolean,
        dragDir: Int,
        busy: Boolean,
        waitingForUser: Boolean = false,
    ): String = when {
        dragging -> if (dragDir < 0) "running-left" else "running-right"
        transient != null && transientDurationMs(transient) > 0 -> transient
        waitingForUser -> "waiting"
        busy -> "running"
        else -> "idle"
    }

    /**
     * 瞬态展示时长：动画一轮的帧时长求和；failed/review 停留加倍——
     * 结果姿态如果只闪一下就走，用户根本看不到出了什么事。
     */
    fun transientDurationMs(name: String): Long {
        val row = CodexPetAnim.ROWS.firstOrNull { it.state == name } ?: return 0
        val sum = row.durations.sum().toLong()
        return if (name == "failed" || name == "review") sum * 2 else sum
    }
}

/**
 * 发送结果信号（ChatScreen → 宠物的最轻接线）：全局单例 + 序号去重，
 * 成功→review、失败→failed。ChatPet 用 LaunchedEffect(last) 消费。
 */
internal object PetTurnSignal {
    var last by mutableStateOf<Pair<Int, Boolean>?>(null)
    private var seq = 0

    /**
     * 「等用户确认」信号（dsh WAITING_FOR_USER→waiting 举手姿态）：当前轮最新过程步骤
     * 是否处于 [AgentStep.State.AWAITING_CONFIRM]。由 [LabApplication] 的全局 trace sink
     * 写入（覆盖打字 / 眼镜语音 / 拍照答题 / 定时自主任务全部 4 条入口）——
     * 每个步骤事件都覆盖写，确认放行后的 OK/FAILED 步骤与 onFinish 收尾自然清 false。
     */
    var waitingConfirm by mutableStateOf(false)

    fun report(ok: Boolean) {
        last = (++seq) to ok
        // 同步给插件宠物覆盖层（host.js 灌 sessions 快照 → 插件播 failed/得意 动画）
        DshPetOverlayState.labOk = ok
        // C-M4：一轮完成 → 官方 turn/end durable 事件（completed/error），推给插件 WebView
        DshEventPush.turnEnd(ok)
    }

    /** 等确认信号写入（唯一调用点：LabApplication trace sink），同步插件覆盖层 */
    fun reportWaiting(waiting: Boolean) {
        waitingConfirm = waiting
        // C-M6：labWaiting 直写改经 DshEventPush.setWaiting——语义不变 + 刷新 lab/agentState 投影
        DshEventPush.setWaiting(waiting)
    }
}

/**
 * 桌宠相位音效（2026-11-23）：SoundPool 播皮肤目录里的 done/failed/click 音频
 * （dsh 生态三种音效协议的原生消费端：相位词根命名 / 唯一 voice 当 done / base64 相位音）。
 * 2.5s 冷却对齐官方 playCooldownMs——连点不糊噪声。加载失败静默跳过（音效是锦上添花）。
 */
internal object PetSoundPlayer {
    private const val TAG = "PetSoundPlayer"
    private const val COOLDOWN_MS = 2_500L

    private var pool: SoundPool? = null
    private val soundIds = mutableMapOf<String, Int>() // phase → SoundPool id
    private var lastPlayedAt = 0L

    /** 换肤时重绑：释放旧池，加载新皮肤全部音效（调用方须在 IO 线程）。 */
    fun bind(skin: PetSkin?) {
        release()
        val sounds = skin?.sounds.orEmpty()
        if (sounds.isEmpty()) return
        val p = SoundPool.Builder()
            .setMaxStreams(2)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .build()
        pool = p
        for ((phase, path) in sounds) {
            val f = File(path)
            if (!f.isFile) continue
            runCatching { soundIds[phase] = p.load(f.absolutePath, 1) }
                .onFailure { Log.w(TAG, "load $phase failed: ${it.message}") }
        }
    }

    /** 播指定相位；冷却期内静默；加载未完成时 play 返回 0 静默跳过。 */
    fun play(phase: String) {
        val id = soundIds[phase] ?: return
        val now = System.currentTimeMillis()
        if (now - lastPlayedAt < COOLDOWN_MS) return
        lastPlayedAt = now
        pool?.play(id, 0.6f, 0.6f, 1, 0, 1f)
    }

    fun release() {
        runCatching { pool?.release() }
        pool = null
        soundIds.clear()
    }
}

/**
 * 桌宠：右下角可拖动的小圆钮，点击唤起快捷面板；AI 忙时换色提示。
 * offset 用 `Modifier.offset {}`（布局层平移，不改自身布局尺寸、不触发重测量）。
 * 皮肤（2026-11-20）：优先渲染激活的 [PetSkin] 两态素材（dsh 桌宠插件提取 / 原生登记），
 * 无皮肤或素材解码失败回落内置 SmartToy 图标——皮肤是纯展示，坏了就当没有。
 *
 * dsh 交互对齐（2026-11-22）：按下即 jumping 瞬态（模拟 dsh hover）、拖拽按方向跑动、
 * 点击 waving、一轮回答收尾 review/failed——全部走 [PetStateMachine] 解析。
 */
@Composable
internal fun ChatPet(
    busy: Boolean,
    /** 等待用户确认姿态（dsh WAITING_FOR_USER→waiting）：PetTurnSignal.waitingConfirm（AWAITING_CONFIRM 步骤） */
    waitingForUser: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { PetSkinStore.loadActive(ctx) }
    val skin = PetSkinStore.activeSkin
    // 相位音效（2026-11-23）：换肤重绑 SoundPool（IO 线程加载），离开组合释放
    DisposableEffect(skin?.id) { onDispose { PetSoundPlayer.release() } }
    LaunchedEffect(skin?.id) { withContext(Dispatchers.IO) { PetSoundPlayer.bind(skin) } }
    // dsh 桌宠设置消费端（2026-11-22）：设置卡片写入（bridge bump）时重读 prefs
    var petVals by remember { mutableStateOf(DshPetSettings.read(ctx)) }
    LaunchedEffect(PetSettingsSignal.version) { petVals = DshPetSettings.read(ctx) }
    val view = LocalView.current
    val petSizePx = with(LocalDensity.current) { (96.dp * petVals.petScale).toPx() }
    // 位置记忆（官方 pet 同款行为）：拖完落 prefs，冷启动恢复
    val prefs = remember { ctx.getSharedPreferences("chat_pet", Context.MODE_PRIVATE) }
    var offset by remember {
        mutableStateOf(Offset(prefs.getFloat("offset_x", 0f), prefs.getFloat("offset_y", 0f)))
    }
    // 锚点几何：桌宠未拖动时的窗内坐标 + 窗口尺寸——全屏拖动的钳制依据。
    // positionInRoot 已包含 offset，减掉即得基准锚点；窗口尺寸取 root 坐标系。
    var geo by remember { mutableStateOf(PetGeo()) }
    /**
     * 位置自愈是否已做过（每次进组合只做一次）。
     *
     * 🚨 2026-12-13 真机「桌宠不显示了」（用户反馈）：持久化的 offset 只在下一次拖动时
     * 才被 [SidePanelLogic.clampOffset] 约束，**冷启动直接按原值渲染**。而 offset 是在
     * 当时那套几何下被合法存下来的——最典型的是**键盘弹起时**：输入区被顶高、锚点跟着上移，
     * 此时把桌宠拖到屏幕底部存下 `offset_y=+167px`；键盘收起后锚点回落，这个 +167 就落到
     * 输入区下面（后绘制的输入条背景盖住它）⇒ 用户看到「桌宠消失了」。
     * 设备实测正是这一形态：chat_pet.xml offset_y=167.26（96dp 桌宠 ≈ 312px）。
     *
     * 修法：拿到第一个有效几何时，按**父容器（聊天内容区）**口径把持久化偏移夹一遍——
     * 只夹这一次，拖动期仍按窗口口径自由拖（保留 2026-11-20「全屏任意位置」的要求）。
     */
    var healed by remember { mutableStateOf(false) }
    // 瞬态与拖拽（dsh playTransient 同款）：transient 非空时播一轮自动清 null 回基态
    var transient by remember { mutableStateOf<String?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var dragDir by remember { mutableStateOf(1) }
    // 睡觉状态（dsh sleepAfterMs 默认 60s）：最后一次活动静默超时即睡；触摸/忙碌/收尾信号唤醒
    var sleeping by remember { mutableStateOf(false) }
    var lastActivityAt by remember { mutableStateOf(System.currentTimeMillis()) }
    val wake = {
        lastActivityAt = System.currentTimeMillis()
        sleeping = false
    }
    val playTransient: (String) -> Unit = { transient = it }
    LaunchedEffect(transient) {
        val t = transient ?: return@LaunchedEffect
        delay(PetStateMachine.transientDurationMs(t))
        transient = null
    }
    // 一轮回答收尾（dsh SUCCESS→review / ERROR→failed）：last 变化即重播并唤醒
    LaunchedEffect(PetTurnSignal.last) {
        val sig = PetTurnSignal.last ?: return@LaunchedEffect
        wake()
        PetSoundPlayer.play(if (sig.second) "done" else "failed")
        playTransient(if (sig.second) "review" else "failed")
    }
    // 等用户确认（AWAITING_CONFIRM）：进入 waiting 姿态前先唤醒（别让宠物举着手睡觉）
    LaunchedEffect(waitingForUser) { if (waitingForUser) wake() }
    // AI 忙碌即唤醒（dsh WORKING→running 语义）
    LaunchedEffect(busy) {
        if (busy) wake()
        while (true) {
            delay(5000)
            if (!busy && PetSleepLogic.shouldSleep(lastActivityAt, System.currentTimeMillis())) {
                sleeping = true
            }
        }
    }
    // dsh enabled=false 或 hideWhenIdle 且空闲：宠物整个不渲染（隐藏期间侧栏走边缘右滑）
    if (!petVals.enabled ||
        (petVals.hideWhenIdle && !busy && !waitingForUser && transient == null && !dragging)
    ) {
        return
    }
    // 出场动画 + 点击弹跳（2026-11-23，dsh JS 宿主通用动效的 Kotlin 复刻，全皮肤通用）：
    // 入组合弹簧放大（appear 0→1），点击先压扁再弹回（bounce）
    val appear = remember { Animatable(0f) }
    val bounce = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        appear.animateTo(
            1f,
            spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        )
    }
    val petScope = rememberCoroutineScope()
    Box(
        modifier = modifier
            .offset { IntOffset(offset.x.roundToInt(), offset.y.roundToInt()) }
            .size(96.dp * petVals.petScale)
            .alpha(if (sleeping && !busy) 0.4f else 1f)
            .onGloballyPositioned { coords ->
                val root = coords.findRootCoordinates()
                geo = PetGeo(
                    baseX = coords.positionInRoot().x - offset.x,
                    baseY = coords.positionInRoot().y - offset.y,
                    rootW = root.size.width.toFloat(),
                    rootH = root.size.height.toFloat(),
                )
                // 一次性自愈（见 healed 注释）：按可见父容器口径纠正持久化偏移。
                if (!healed) {
                    val parent = coords.parentLayoutCoordinates
                    val boxW = parent?.size?.width?.toFloat() ?: 0f
                    val boxH = parent?.size?.height?.toFloat() ?: 0f
                    // 兜底判据：父容器必须明显大于桌宠，否则（拿到的是一层包装节点）不夹，
                    // 宁可不自愈也不能把桌宠按到角落里。
                    if (boxW > petSizePx * 2f && boxH > petSizePx * 2f) {
                        healed = true
                        val inParent = coords.positionInParent()
                        val (cx, cy) = SidePanelLogic.clampOffset(
                            offset.x, offset.y,
                            inParent.x - offset.x, inParent.y - offset.y,
                            boxW, boxH, petSizePx,
                        )
                        if (cx != offset.x || cy != offset.y) {
                            Log.i(
                                "ChatPet",
                                "桌宠位置自愈：(${offset.x},${offset.y}) -> ($cx,$cy) 父容器 ${boxW}x$boxH",
                            )
                            offset = Offset(cx, cy)
                            prefs.edit().putFloat("offset_x", cx).putFloat("offset_y", cy).apply()
                        }
                    }
                }
            }
            // 2026-11-20 用户要求：去掉圆形底（那圈底板挡形象），裸图渲染；
            // 忙闲状态改用右下角小圆点表达（原来靠底板变色）。
            .pointerInput(view.width, view.height) {
                detectDragGestures(
                    // 按下即跳一下（dsh hover→jumping 的触摸等价物）并唤醒；拖拽中按方向跑
                    onDragStart = {
                        wake()
                        dragging = true
                        playTransient("jumping")
                    },
                    onDragEnd = {
                        dragging = false
                        wake()
                        prefs.edit()
                            .putFloat("offset_x", offset.x)
                            .putFloat("offset_y", offset.y)
                            .apply()
                    },
                    onDragCancel = { dragging = false },
                ) { change, drag ->
                    change.consume()
                    if (drag.x != 0f) dragDir = if (drag.x < 0f) -1 else 1
                    val (x, y) = SidePanelLogic.clampOffset(
                        offset.x + drag.x, offset.y + drag.y,
                        geo.baseX, geo.baseY, geo.rootW, geo.rootH, petSizePx,
                    )
                    offset = Offset(x, y)
                }
            }
            .clickable {
                wake()
                com.rokidlab.phone.platform.LabHaptics.tap(ctx)
                PetSoundPlayer.play("click")
                petScope.launch {
                    bounce.snapTo(0.82f)
                    bounce.animateTo(
                        1f,
                        spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
                    )
                }
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        // 动效缩放施加在内层（外层 Box 的 size/offset 是拖拽与点击的稳定命中区）
        Box(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                val s = appear.value * bounce.value
                scaleX = s
                scaleY = s
            },
            contentAlignment = Alignment.Center,
        ) {
            when {
                // webm 透明视频皮肤（2026-11-23 T4）：dsh-pet 官方 VP9 alpha 视频池，
                // Chromium WebView 播放（media3 无可发布的 vp9 软解扩展，硬解丢 alpha）
                skin?.videos?.isNotEmpty() == true -> WebmPetView(
                    skin = skin,
                    phase = when {
                        transient == "jumping" -> "click"
                        transient == "failed" -> "failed"
                        transient == "review" -> "done"
                        busy || dragging -> "busy"
                        else -> "idle"
                    },
                    scale = petVals.petScale,
                )
                // in-frame 帧序列皮肤（2026-11-23）：Lab 事件 → 清单状态名，逐帧轮播
                skin?.framesPath != null -> InFramePetView(
                    skin = skin,
                    labState = when {
                        transient == "failed" -> "error"
                        waitingForUser -> "ask"
                        busy || dragging -> "think"
                        else -> "default"
                    },
                    scale = petVals.petScale,
                )
                // dsh 官方 Codex 精灵图皮肤：逐帧动画（复刻官方 9 行帧表与每帧时长）
                skin?.spriteSheetPath != null -> CodexPetView(
                    sheetPath = skin.spriteSheetPath,
                    state = PetStateMachine.resolve(transient, dragging, dragDir, busy, waitingForUser),
                    scale = petVals.petScale,
                )
                skin != null -> SkinPetImage(skin = skin, busy = busy)
                else -> Icon(
                    imageVector = Icons.Filled.SmartToy,
                    contentDescription = stringResource(R.string.chat_pet_desc),
                    tint = BrewChat,
                    modifier = Modifier.size(48.dp),
                )
            }
        }
    }
}

/**
 * dsh 官方 Codex 精灵图协议（2026-11-21，从 dsh-desktop-pet@0.2.0 源码逐字复刻）：
 * 192×208 单元格，行优先从左到右排帧，9 行动画各帧独立时长（ms）。
 * 行序即图集行序：row 0 = idle … row 8 = review（官方 ANIMATION_ROWS）。
 */
internal object CodexPetAnim {
    const val CELL_W = 192
    const val CELL_H = 208

    data class Row(val state: String, val durations: List<Int>)

    val ROWS = listOf(
        Row("idle", listOf(280, 110, 110, 140, 140, 320)),
        Row("running-right", listOf(120, 120, 120, 120, 120, 120, 120, 220)),
        Row("running-left", listOf(120, 120, 120, 120, 120, 120, 120, 220)),
        Row("waving", listOf(140, 140, 140, 280)),
        Row("jumping", listOf(140, 140, 140, 140, 280)),
        // failed 行（官方 row 5，8 帧）：行序必须与图集一致，waiting 起的行号才会对齐
        Row("failed", listOf(140, 140, 140, 140, 140, 140, 140, 240)),
        Row("waiting", listOf(150, 150, 150, 150, 150, 260)),
        Row("running", listOf(120, 120, 120, 120, 120, 220)),
        Row("review", listOf(150, 150, 150, 150, 150, 280)),
    )

    private val INDEX = ROWS.withIndex().associate { (i, r) -> r.state to i }

    fun rowIndexOf(state: String): Int = INDEX[state] ?: 0
    fun frameCount(state: String): Int = ROWS[rowIndexOf(state)].durations.size
    fun durationMs(state: String, frame: Int): Int =
        ROWS[rowIndexOf(state)].durations[frame % frameCount(state)]

    /** 帧的图集源矩形（官方 frameRect：行优先，x = 帧号×192，y = 行号×208） */
    fun frameX(state: String, frame: Int): Int = (frame % frameCount(state)) * CELL_W
    fun frameY(state: String): Int = rowIndexOf(state) * CELL_H
}

/** 精灵图逐帧渲染：图集解码一次（降采样 2×→96×104 单元格），按官方帧时长循环。 */
@Composable
private fun CodexPetView(sheetPath: String, state: String, scale: Float = 1f) {
    val sheet = remember(sheetPath) { decodeSpriteSheet(sheetPath) }
    if (sheet == null) {
        Icon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = stringResource(R.string.chat_pet_desc),
            tint = BrewChat,
            modifier = Modifier.size(48.dp),
        )
        return
    }
    var frame by remember(state) { mutableStateOf(0) }
    // 采样系数：全分辨率图集宽 = 192×8=1536；解码已降采样时宽减半，系数 2
    val factor = max(1, (CodexPetAnim.CELL_W * 8) / sheet.width)
    val srcCellW = sheet.width / 8
    val srcCellH = sheet.height / 9
    // 越界防护：非标准图集列数不足时按实际列数截断帧循环
    val effFrameCount = min(CodexPetAnim.frameCount(state), (sheet.width / srcCellW).coerceAtLeast(1))
    LaunchedEffect(state, effFrameCount) {
        while (true) {
            delay(CodexPetAnim.durationMs(state, frame).toLong())
            frame = (frame + 1) % effFrameCount
        }
    }
    // petScale（dsh 0.5×~4×）：Canvas 尺寸乘系数，dstSize 随 size 走、图集分帧不受影响
    Canvas(modifier = Modifier.size(96.dp * scale, 104.dp * scale)) { // 单元格 192:208 比例（96×104dp），不压扁
        drawImage(
            image = sheet.asImageBitmap(),
            srcOffset = IntOffset(
                CodexPetAnim.frameX(state, frame) / factor,
                CodexPetAnim.frameY(state) / factor,
            ),
            srcSize = IntSize(srcCellW, srcCellH),
            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
            filterQuality = FilterQuality.High,
        )
    }
}

/** 解码精灵图集：降采样到长边 ≤1024（单元 96×104），失败返回 null 回落默认图标。 */
private fun decodeSpriteSheet(path: String): android.graphics.Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) sample *= 2
    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

/** 皮肤渲染分派（2026-11-23）：gif/动图 webp 走 AnimatedImageDrawable（ImageDecoder，
 * minSdk 28 正好覆盖），其余走 BitmapFactory 静态解码——动图皮肤不再被压成第一帧。 */
@Composable
private fun SkinPetImage(skin: PetSkin, busy: Boolean) {
    val path = if (busy) skin.busyPath ?: skin.idlePath else skin.idlePath
    if (path.endsWith(".gif", true) || path.endsWith(".webp", true)) {
        AnimatedPetImage(path = path)
    } else {
        StaticBitmapImage(path = path)
    }
}

/** gif/动画 webp 逐帧播放（AndroidView + ImageView 承载 AnimatedImageDrawable）；解码失败回落静态。
 *  换路径（busy↔idle / 换肤）时保留上一张动图做占位，新动图解好后原地替换，避免闪 SmartToy。 */
@Composable
private fun AnimatedPetImage(path: String) {
    // 不 remember(path)：shown 保留「上一张(path, drawable)」直到新路径解完
    var shown by remember { mutableStateOf<Pair<String, Drawable?>?>(null) }
    LaunchedEffect(path) {
        if (shown?.first == path && shown?.second != null) return@LaunchedEffect
        val d = withContext(Dispatchers.IO) { decodeAnimatedDrawable(path) }
        shown = path to d
    }
    val d = shown?.second
    val failed = shown?.first == path && shown?.second == null
    when {
        d != null -> AndroidView(
            factory = { ctx ->
                ImageView(ctx).apply {
                    setImageDrawable(d)
                    (d as? AnimatedImageDrawable)?.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    (d as? AnimatedImageDrawable)?.start()
                }
            },
            update = { iv ->
                if (iv.drawable !== d) iv.setImageDrawable(d)
                (d as? AnimatedImageDrawable)?.let { if (!it.isRunning) it.start() }
            },
        )
        failed -> StaticBitmapImage(path = path)
        else -> Icon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = stringResource(R.string.chat_pet_desc),
            tint = BrewChat,
            modifier = Modifier.size(48.dp),
        )
    }
}

/**
 * 动图解码：ImageDecoder.decodeDrawable（gif/动画 webp → AnimatedImageDrawable，静图 → BitmapDrawable）。
 * 长边压到 384（96dp 渲染足够）；任何解码异常返回 null（坏素材当静态处理）。
 */
private fun decodeAnimatedDrawable(path: String): Drawable? = runCatching {
    val source = ImageDecoder.createSource(File(path))
    ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        val longSide = maxOf(w, h)
        if (longSide > 384) decoder.setTargetSize(w * 384 / longSide, h * 384 / longSide)
    }
}.getOrNull()

/**
 * 静态位图渲染（png/jpg/老皮肤；也是动图解码失败的兜底）。
 *
 * 顺滑切换（2026-12-14）：
 * - 命中 [SkinBitmapCache] 时首帧直接有图，不再先闪一下 SmartToy 图标；
 * - 不 `remember(path)`：换图（busy↔idle / 换肤）期间旧图继续显示，新图解好后
 *   `Crossfade(180ms)` 过渡；解码失败才淡回 SmartToy。
 */
@Composable
private fun StaticBitmapImage(path: String) {
    var shown by remember {
        mutableStateOf<Pair<String, android.graphics.Bitmap?>?>(
            SkinBitmapCache.get(path)?.let { path to it },
        )
    }
    LaunchedEffect(path) {
        if (shown?.first == path && shown?.second != null) return@LaunchedEffect
        val bmp = decodeSkinImage(path)
        shown = path to bmp
    }
    Crossfade(targetState = shown?.second, animationSpec = tween(180), label = "pet-face") { face ->
        if (face != null) {
            Image(
                bitmap = face.asImageBitmap(),
                contentDescription = stringResource(R.string.chat_pet_desc),
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(96.dp),
            )
        } else {
            Icon(
                imageVector = Icons.Filled.SmartToy,
                contentDescription = stringResource(R.string.chat_pet_desc),
                tint = BrewChat,
                modifier = Modifier.size(48.dp),
            )
        }
    }
}

/**
 * 皮肤静态位图内存缓存（LRU，16 张，384px 长边 × 4B ≈ 0.6MB/张上限）。
 * key 带 `lastModified:length`：重新导入同路径覆盖文件时自然失效，不会显示旧图。
 */
private object SkinBitmapCache {
    private const val MAX = 16
    private val map = object : LinkedHashMap<String, android.graphics.Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, android.graphics.Bitmap>?): Boolean =
            size > MAX
    }

    private fun key(path: String): String {
        val f = File(path)
        return "$path@${f.lastModified()}:${f.length()}"
    }

    @Synchronized
    fun get(path: String): android.graphics.Bitmap? =
        map[key(path)]?.takeIf { !it.isRecycled }

    @Synchronized
    fun put(path: String, bmp: android.graphics.Bitmap) {
        map[key(path)] = bmp
    }
}

/**
 * in-frame 帧序列清单（frames.json，导入器 pickInFrame 归一化产物）：
 * states[state] = {frames:[本地文件名], delay}。纯函数可测。
 */
internal object InFrameManifest {
    data class State(val frames: List<String>, val delayMs: Long)

    fun parse(json: String): Map<String, State>? = runCatching {
        val o = JSONObject(json)
        val st = o.optJSONObject("states") ?: return null
        val out = mutableMapOf<String, State>()
        for (key in st.keys()) {
            val so = st.optJSONObject(key) ?: continue
            val arr = so.optJSONArray("frames") ?: continue
            val frames = (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
            if (frames.isNotEmpty()) {
                out[key] = State(frames, so.optLong("delay", 500L).coerceIn(50L, 2000L))
            }
        }
        out.ifEmpty { null }
    }.getOrNull()
}

/**
 * in-frame 帧序列皮肤渲染（2026-11-23，dsh-pet-in-frame 协议的 Kotlin 复刻）：
 * Lab 事件映射清单状态名（缺状态落 default，再缺落第一个），帧位图逐帧轮播。
 */
@Composable
private fun InFramePetView(skin: PetSkin, labState: String, scale: Float) {
    val dir = remember(skin.id) { File(skin.framesPath ?: "").parentFile }
    // 清单读取走 IO（readText 不许在主线程）
    var states by remember(skin.framesPath) { mutableStateOf<Map<String, InFrameManifest.State>?>(null) }
    LaunchedEffect(skin.framesPath) {
        states = withContext(Dispatchers.IO) {
            skin.framesPath?.let { p -> runCatching { InFrameManifest.parse(File(p).readText()) }.getOrNull() }
        }
    }
    val st = states?.let { m ->
        m[labState] ?: m["default"] ?: m.values.firstOrNull()
    }
    if (dir == null || st == null) {
        Icon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = stringResource(R.string.chat_pet_desc),
            tint = BrewChat,
            modifier = Modifier.size(48.dp),
        )
        return
    }
    // 帧位图按需解码（IO 线程，384px 天花板，帧 ≤32 张内存可控）
    val bitmaps by produceState<List<android.graphics.Bitmap>>(
        initialValue = emptyList(),
        key1 = st,
    ) {
        value = withContext(Dispatchers.IO) {
            st.frames.mapNotNull { f -> decodeSkinImage(File(dir, f).absolutePath) }
        }
    }
    val frames = bitmaps
    if (frames.isEmpty()) {
        Icon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = stringResource(R.string.chat_pet_desc),
            tint = BrewChat,
            modifier = Modifier.size(48.dp),
        )
        return
    }
    var frame by remember(st) { mutableStateOf(0) }
    LaunchedEffect(st, frames.size) {
        while (true) {
            delay(st.delayMs)
            frame = (frame + 1) % frames.size
        }
    }
    Image(
        bitmap = frames[frame % frames.size].asImageBitmap(),
        contentDescription = stringResource(R.string.chat_pet_desc),
        contentScale = ContentScale.Fit,
        modifier = Modifier.size(96.dp * scale),
    )
}

/** 桌宠拖动钳制的几何快照（锚点 + 窗口尺寸）。 */
private data class PetGeo(val baseX: Float = 0f, val baseY: Float = 0f, val rootW: Float = 0f, val rootH: Float = 0f)

/**
 * webm 透明视频皮肤渲染（2026-11-23 T4，dsh-pet 官方 VP9 alpha 视频池）：
 * Chromium WebView 原生支持 VP9 alpha 合成（media3 无可发布的 vp9 软解扩展，
 * MediaCodec 硬解 VP9 会丢 alpha 通道黑底）——透明背景 &lt;video&gt; 直播落盘 webm，
 * 零桥接零 JS。idle/busy 循环，click/done/failed 播一轮由上层 phase 切回 idle。
 */
@Composable
private fun WebmPetView(skin: PetSkin, phase: String, scale: Float) {
    val path = skin.videos[phase] ?: skin.videos["idle"]
    if (path == null) {
        Icon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = stringResource(R.string.chat_pet_desc),
            tint = BrewChat,
            modifier = Modifier.size(48.dp),
        )
        return
    }
    val loop = phase == "idle" || phase == "busy"
    val html = remember(path, loop) { petVideoHtml(path, loop) }
    /**
     * 视频是否真的出帧（null = 还在等）。
     *
     * 🚨 2026-12-13：旧实现「轮询 30 次仍没就绪 ⇒ 兜底 alpha=1」是假兜底——alpha 只决定
     * **合成**，video 没解出帧时那块区域照样是空的：桌宠等于消失，且没有任何回落。
     * 现在把判据改成**真出帧**（readyState >= 3）才算成功，否则降级成静态立绘
     * （皮肤都有 idle.png），屏幕右下角永远有东西。
     */
    // 注意：状态对象不按 path 重建——AndroidView 的 WebViewClient 闭包捕获的是同一个
    // State；按 path remember 会让换片后的回调写到已废弃的旧 State 上。
    var videoReady by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(path) { videoReady = null }
    if (videoReady == false) {
        // 降级静态立绘：淡入而不是硬切（视频块 alpha 一直是 0，硬切会显得突兀）
        val fade = remember { Animatable(0f) }
        LaunchedEffect(Unit) { fade.animateTo(1f, tween(180)) }
        Box(Modifier.alpha(fade.value)) {
            SkinPetImage(skin = skin, busy = phase == "busy" || phase == "done" || phase == "failed")
        }
        return
    }
    AndroidView(
        modifier = Modifier.size(96.dp * scale, 128.dp * scale),
        factory = { ctx ->
            val holder = WebmPageTag()
            android.webkit.WebView(ctx).apply {
                tag = holder
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                // 首帧前不可见（与覆盖层同因，见 DshPetOverlay.buildWebView 的长注释）：
                // video WebView 冷启动同样会先画出浅色/杂色底。只在首次装载时置 0，
                // 后续 phase 换片（idle→busy）保持可见，否则每次动作都闪一下。
                alpha = 0f
                settings.allowFileAccess = true
                // 🎬 需要 JS 才能问 video 的就绪状态（HTML 是本类自己拼的、素材是本地
                // webm，无外部输入，开启安全）。onPageFinished 只代表 HTML 解析完，
                // 视频此时往往还没解码出首帧——按它淡入仍会看到白块。
                settings.javaScriptEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                // 触摸穿透：点击/拖拽归外层宠物容器，WebView 只当显示器
                isEnabled = false
                isClickable = false
                isFocusable = false
                webViewClient = object : android.webkit.WebViewClient() {
                    override fun onPageFinished(view: android.webkit.WebView, url: String?) {
                        super.onPageFinished(view, url)
                        // 等 video.readyState >= HAVE_FUTURE_DATA(3) 再淡入；30 次
                        // （约 1.5s）仍不就绪 ⇒ 判失败，交给上面的静态立绘兜底。
                        // token 区分页面代次：换片后上一页残留的 poll 自动失效。
                        val token = ++holder.token
                        var tries = 0
                        var done = false
                        fun poll() {
                            if (done || holder.token != token) return
                            view.evaluateJavascript(
                                "(function(){var v=document.querySelector('video');return v?v.readyState:-1})()",
                            ) { raw ->
                                if (holder.token != token) return@evaluateJavascript
                                val st = raw?.trim()?.toIntOrNull() ?: -1
                                when {
                                    st >= 3 -> {
                                        done = true
                                        videoReady = true
                                        view.animate().alpha(1f).setDuration(120L).start()
                                    }
                                    tries++ < 30 -> view.postDelayed({ poll() }, 50L)
                                    else -> {
                                        done = true
                                        Log.w("ChatPet", "webm 未出帧（readyState=$st），降级静态立绘：$path")
                                        videoReady = false
                                    }
                                }
                            }
                        }
                        view.postDelayed({ poll() }, 50L)
                    }
                }
            }
        },
        update = { wv ->
            val holder = wv.tag as? WebmPageTag ?: return@AndroidView
            if (holder.html != html) {
                val firstLoad = holder.html == null
                holder.html = html
                if (firstLoad) {
                    // 只在首次装载置 0；显示由 onPageFinished 的 readyState 轮询驱动（自带兜底）
                    wv.alpha = 0f
                }
                val dir = File(path).parent ?: "/"
                wv.loadDataWithBaseURL("file://$dir/", html, "text/html", "utf-8", null)
            }
        },
    )
}

/** WebmPetView 的 WebView tag：记录已装载 HTML + 页面代次（换片时让旧 poll 失效）。 */
private class WebmPageTag(var html: String? = null, var token: Int = 0)

/** 透明背景 <video> 宿主页：src 用相对名（baseURL 指向皮肤目录），loop 由相位决定。 */
private fun petVideoHtml(videoPath: String, loop: Boolean): String {
    val name = File(videoPath).name
    return "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>" +
        "<style>html,body{margin:0;padding:0;background:transparent;overflow:hidden;height:100%}" +
        "video{width:100%;height:100%;object-fit:contain;background:transparent}</style></head><body>" +
        "<video src='" + name + "' autoplay muted playsinline" + (if (loop) " loop" else "") +
        "></video></body></html>"
}

/** 解码皮肤素材：压到 384px 长边（96dp 渲染足够），失败静默回落默认图标。
 *  ⚠️ 占位兜底：边长 ≤8px 的图（1×1 透明 PNG 是 JS-only 皮肤的占位）直接判失败——
 *  UI 上看起来就是"没图标"，回落 SmartToy 比显示一张肉眼不可见的图更友好。 */
private suspend fun decodeSkinImage(path: String?): android.graphics.Bitmap? {
    if (path == null) return null
    SkinBitmapCache.get(path)?.let { return it }
    return withContext(Dispatchers.IO) {
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            if (bounds.outWidth <= 8 || bounds.outHeight <= 8) return@runCatching null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 384) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()?.also { SkinBitmapCache.put(path, it) }
    }
}
