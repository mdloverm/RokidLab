package com.rokidlab.phone.store

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.ui.input.pointer.pointerInput
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.PsychologyAlt
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.rokidlab.phone.platform.LabHaptics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.AgentSessionManager
import com.rokidlab.phone.ai.AgentStep
import com.rokidlab.phone.ai.AgentTaskStore
import com.rokidlab.phone.ai.StepRetryRunner
import com.rokidlab.phone.ai.ContextUsage
import com.rokidlab.phone.ai.KbDocInfo
import com.rokidlab.phone.ai.KnowledgeBase
import com.rokidlab.phone.ai.PhoneFinder
import com.rokidlab.phone.ai.PhoneCameraCapture
import com.rokidlab.phone.ai.SkillRegistry
import com.rokidlab.phone.ai.WorkflowTemplateStore
import com.rokidlab.phone.ai.dsh.DshCommandLedger
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.ai.dsh.ThemeProfile
import com.rokidlab.phone.ai.dsh.ThemeStore
import com.rokidlab.phone.ai.dsh.WallpaperStore
import com.rokidlab.phone.aiui.AiuiDemoCard
import com.rokidlab.phone.aiui.AiuiDemoController
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.util.decodeSampledBitmap
import androidx.compose.material.icons.outlined.Summarize
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VisibilityOff
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewCoral
import com.rokidlab.phone.design.BrewDialog
import com.rokidlab.phone.design.BrewDialogActions
import com.rokidlab.phone.design.BrewDialogButton
import com.rokidlab.phone.design.BrewDialogContent
import com.rokidlab.phone.design.BrewInfo
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewShapeLarge
import com.rokidlab.phone.design.BrewSuccess
import com.rokidlab.phone.design.BrewText
import com.rokidlab.phone.design.BrewTextBright
import com.rokidlab.phone.design.BrewWarning
import com.rokidlab.phone.design.theme.BrewThemeManager
import com.rokidlab.phone.guide.TourKey
import com.svenjacobs.reveal.RevealShape
import com.svenjacobs.reveal.RevealState
import com.svenjacobs.reveal.revealable
import com.rokidlab.phone.ai.llm.ThinkingPolicy
import com.rokidlab.phone.glasses.CxrLHiRokidSession
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_EFFORT_CEILING
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_TASK_TOKEN_CAP
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_THINKING
import com.rokidlab.phone.glasses.CxrLHiRokidSession.Companion.KEY_AI_THINK_MODE
import com.rokidlab.phone.glasses.PhotoQuizFlow
import com.rokidlab.phone.platform.InteractiveRunManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private const val TAG = "ChatScreen"
private const val CHAT_PREFS = "chat_prefs"
/** 待发送图片缩略图的采样解码上限（M12，2026-10-18）：原图 4000×3000 全量解码 ≈48MB，
 *  正是 ChatImageCache 在华为 P20 上 OOM 的同款路径；1024 对气泡缩略图绰绰有余，
 *  上传前 ChatAttachments 还会另做压缩，画质损失为零。 */
private const val CHAT_THUMB_MAX_PX = 1024
private const val KEY_DEEPSEEK = "deepseek_key"
/** 思考深度与旧布尔的键统一在 CxrLHiRokidSession.Companion，UI 直接持久化，无需等会话初始化。
 *  三档语义（auto/deep/off）与迁移规则统一在 ThinkingPolicy，避免 UI 与下游各写一份。 */

/** 读思考深度：优先 mode 串；老版本只有布尔 → true 迁移为 deep、false 迁移为 auto（行为不变） */
private fun readThinkMode(prefs: android.content.SharedPreferences): String =
    ThinkingPolicy.normalize(
        prefs.getString(KEY_AI_THINK_MODE, null),
        prefs.getBoolean(KEY_AI_THINKING, false),
    )

/** ★ 2a 读 effort 天花板：非法/缺省 → high（不钳），归一化在 ThinkingPolicy */
private fun readEffortCeiling(prefs: android.content.SharedPreferences): String =
    ThinkingPolicy.normalizeCeiling(prefs.getString(KEY_AI_EFFORT_CEILING, null))
/** 是否已在乐奇页就通知权限做过首次提示（只主动弹一次，拒绝后不再打扰） */
private const val KEY_NOTIF_PERM_PROMPTED = "notif_perm_prompted_for_lab"

/** 欢迎页建议词自定义持久化：chat_suggest_0..5，缺省/空 = 用内置默认（长按建议词编辑） */
private const val KEY_SUGGEST_PREFIX = "chat_suggest_"

/** 聊天消息 */
internal data class ChatMsg(
    val id: Long,
    val isUser: Boolean,
    val content: String,
    val time: String,
    val isStatus: Boolean = false,
    /** 非空表示这是一条图片消息：content 作 caption 渲染，imageUrl 由 [ChatBubble] 异步加载并显示 */
    val imageUrl: String? = null,
    /**
     * AI 回答的**过程**（思考 / 工具调用），渲染在正文之上的「过程」区块里。
     *
     * 为什么挂在同一条消息上而不是单独发一条：工具调用发生在正文之前（正文是工具循环跑完
     * 才流式生成的），若单独成条会插在正文前把「回答」和「问题」隔开，视觉上割裂；
     * 挂在消息上则天然随该轮回答一起滚动、一起落盘、一起被 [ChatStateHolder.finalizeLastAi] 收尾。
     *
     * 用户消息恒为空。空列表 = 该条没有过程可展示（普通闲聊、旧历史记录）。
     */
    val trace: List<com.rokidlab.phone.ai.AgentStep> = emptyList(),
    /**
     * 这一轮的 token 成本，展示在「过程」区块右下角（见 `TraceBlock`）。
     *
     * ★ 为什么挂在消息上而不是"要用时再查事件流"：过程区块是**逐条消息**渲染的，
     *   而"最近一轮的用量"只有一个 —— 拿它去填每条历史消息会显示**错误的数字**
     *   （旧消息被贴上新消息的成本）。成本必须跟着产生它的那一条走。
     *
     * ⚠️ 可空，含义是"**服务端没返回用量**"或"这条是旧记录"，不是 0。
     */
    val usage: MsgUsage? = null,
    /**
     * 这条消息属于**事件流的第几轮**（`null` = 旧记录，或这一轮没进事件流）。
     *
     * ★ 为什么需要它：会话记录图（节点连接图）是**事件流**的视图，而"编辑重发 / 删除"
     *   作用在**UI 消息**上。两边的条数**不天然相等** —— 拍照答题与定时自主任务传
     *   `recordHistory = false`，UI 有消息但事件流里没有对应轮次。
     *   ⇒ 按"第几条"去对齐会**错位改错条**（用户改一条、动的是另一条，静默且破坏性强）。
     *   带上轮号，映射就是精确的；找不到对应轮号时视图只给「复制」，不给编辑/删除。
     */
    val turn: Int? = null,
    /**
     * 本地文本附件（用户上传的文件、或 AI 用 `run_shell` 写出来的文件）：绝对路径。
     *
     * ★ 为什么存**路径**而不是正文：正文可能有十几万字，塞进历史 JSONL 会让聊天记录文件
     *   涨到几十 MB，而每次落盘/读取都要整条过一遍。正文留在磁盘上，卡片按需读。
     *   ⇒ 文件卡是"只读预览"，也刻意不做"在气泡里就地编辑"。
     *
     * ⚠️ 路径指向应用目录 / 共享目录（`Download/Lab`）。被用户手动清掉后卡片会显示"文件已不在"。
     */
    val filePath: String? = null,
    /** 附件显示名（带扩展名，卡片标题用） */
    val fileName: String? = null,
    /** 附件字符数（文件卡显示"约 N 字"；null = 未知，例如二进制或还没读过） */
    val fileChars: Int? = null,
    /**
     * 非空 = 这是一条**运行卡片**消息（本地交互式程序的输出流，[InteractiveRunManager]）。
     *
     * ★ **刻意不落盘**：运行是临时的（程序结束卡片只留最终输出，但程序/输出在会话重放里
     *   没有意义），且输出高频原地更新 —— 走 [ChatStateHolder.addRunCard] 的独立入口，
     *   不进 [ChatStateHolder.persist]。会话重载后运行卡自然消失（和"过程"不落盘同理）。
     */
    val runId: String? = null,
    /**
     * 本条是**发送失败**的提示条（回复失败 / 发送失败）：气泡内直接给「重试」入口，
     * 不再让用户长按找「重新生成」。只对 AI 提示条为 true。
     */
    val failed: Boolean = false,
    /**
     * 本条回复是否半截（被中断 / 预算用尽，事件流 `TurnEndReason` 派生）。
     * 气泡内显示轻量「（半截）」标记（P1-8）。旧历史默认 false，无需迁移。
     */
    val partial: Boolean = false,
    /**
     * 重新生成的历史版本（P2b，对标 ChatGPT ‹N/N›）：对本条回复点「重新生成」时，
     * 旧回答**不删除**，先归档进这里，新一版流式写入主字段。空列表 = 单版本（无翻页器）。
     *
     * ★ 为什么挂在消息上而不是单独存：翻页要同时换「过程卡 + 正文 + 成本 + 时间」，
     *   它们本来就都在这条消息上；拆开存必然出现两份数据对不上的漂移。
     *
     * ⚠️ 工具轮的回答分家（过程在锚点消息、正文在后面独立气泡）——归档与翻页
     *   由 [ChatStateHolder.replyCompanionIndex] 把两者拼回一版，见 [MsgVersion]。
     */
    val versions: List<MsgVersion> = emptyList(),
    /**
     * 当前显示的版本在虚拟序列 [versions] + {主字段} 中的位置：
     * `== versions.size` 表示主字段本体（最新一版 / 流式中的新一版），`< versions.size`
     * 表示正在翻看归档中的某一版。落盘恢复后据此还原翻页位置。
     */
    val versionIndex: Int = 0,
)

/**
 * 一轮的 token 成本（面板展示用）。
 *
 * 三个字段**都可空**，含义一律是"不知道"：
 * - 服务端不支持 `stream_options.include_usage` 时不返回 token 数；
 * - 调用次数是我们自己的事实，通常有值。
 *
 * ⇒ 展示侧必须据此换口径（说"用量未知"），**不能兜成 0** —— 面板上写"输入 0 / 输出 0"
 *   是错误信息，比不显示更糟。
 */
internal data class MsgUsage(
    val inputTokens: Int?,
    /** 本轮**所有**模型调用的输入 token 合计（工具循环 = 多次请求，输入每轮都要重发，它才是大头） */
    val outputTokens: Int?,
    /** 输入中命中服务端前缀缓存的部分（null = 服务端没给；连续为 0 = 前缀稳定性退化警报） */
    val promptCacheHitTokens: Int? = null,
    /** 本轮模型调用次数（>1 = 走了工具循环） */
    val modelCalls: Int?,
    val elapsedMs: Long?,
)

/**
 * 一版回答的历史快照（P2b 重新生成版本导航）。
 *
 * [ChatMsg.versions] 存的是"**非当前显示**"的那些版；当前显示的版本就是消息主字段本体。
 * 对换式翻页（[ChatStateHolder.switchVersion]）保证 versions ∪ {主字段} 恒等于全部历史版本、
 * 每版恰好一份 —— 重新生成只追加、永不覆盖。
 *
 * ⚠️ 工具轮的回答会**分家**：过程卡在锚点消息、正文流在它后面的独立气泡里。
 * 归档/翻页时两者必须拼回一版（见 [ChatStateHolder.replyCompanionIndex]），
 * 否则翻页只换过程卡、正文纹丝不动。
 */
internal data class MsgVersion(
    val content: String,
    val trace: List<com.rokidlab.phone.ai.AgentStep> = emptyList(),
    val usage: MsgUsage? = null,
    val time: String = "",
    val partial: Boolean = false,
)

/**
 * 刚收尾那一轮的身份与成本：轮号 + 用量，一起落到那条 AI 消息上。
 *
 * 两者必须同源（同一次 `lastTurn` 快照）：分开取两次会在"取完轮号又结束了一轮"时错位，
 * 而错位的后果是**编辑/删除作用到别的消息上** —— 比数字错更严重。
 */
internal data class TurnStamp(val turn: Int, val usage: MsgUsage, val partial: Boolean = false)

/**
 * 「/」快捷菜单的一条**内置指令**（label 同时是键入路径的精确匹配词）。
 *
 * 为什么指令列表不放文件级常量：三个动作都要闭包 ChatModule 里的状态
 * （showClearConfirm / input / send），只能在组合作用域内构建。
 */
private data class SlashCommand(
    val label: String,
    val icon: ImageVector,
    /** 过滤用的别名（用户打 `/plan` 等 ASCII 名也能搜到中文标签的命令） */
    val aliases: List<String> = emptyList(),
    val exec: () -> Unit,
)

/**
 * 乐奇聊天 — 文字对话界面
 * 上方对话列表 + 下方输入框/发送按钮；进入时先弹出 DeepSeek API Key 设置对话框。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatModule(app: LabApplication, revealState: RevealState) {
    val ctx = LocalContext.current
    // 进入聊天页时确保眼镜端 RokidLink 在运行（2026-11-19）：此前只有 Activity onResume
    // 触发一次，应用内从主页切到聊天页不会再尝试拉起——用户反馈"进聊天 link 没自动起来"。
    // 内部有引导 READY / 已运行去重 / 用户已停止 / 未授权四道门 + skip 原因日志（RokidLinkAuto）。
    LaunchedEffect(Unit) {
        (ctx as? com.rokidlab.phone.app.MainActivity)?.rokidLinkController?.ensureRokidLinkRunning()
    }
    val prefs = remember { ctx.getSharedPreferences(CHAT_PREFS, Context.MODE_PRIVATE) }
    val savedKey = remember { prefs.getString(KEY_DEEPSEEK, "").orEmpty() }

    // ── 主题聊天排版（2026-11-24 多皮肤拆包）：激活主题 layoutStyle=="nerv" →
    //    气泡/标题/引用/分隔线走 EVA 风格（ChatBubble/ChatMarkdownBody 的 nerv 分支）。
    //    主题没有 layoutStyle（含默认主题）= false，观感零变化 ──
    var nervLayout by remember { mutableStateOf(false) }
    LaunchedEffect(BrewThemeManager.activeCustomId) {
        nervLayout = withContext(Dispatchers.IO) {
            runCatching {
                val id = BrewThemeManager.activeCustomId ?: return@runCatching false
                ThemeStore.list(ctx).firstOrNull { it.id == id }?.layoutStyle == "nerv"
            }.getOrDefault(false)
        }
    }

    // 聊天消息状态由全局 ChatStateHolder 持有，切到其他页面再切回不会清空
    val messages = ChatStateHolder.messages
    // 会话列表与当前会话标题同源（ChatStateHolder.sessions + currentSessionId 都是可观察状态）：
    // 切会话、首条消息派生标题、重命名都会让标题栏自动重组
    val sessions = ChatStateHolder.sessions
    val currentSessionTitle = sessions
        .firstOrNull { it.id == ChatStateHolder.currentSessionId }
        ?.title
        ?: stringResource(R.string.chat_title)
    // 输入草稿按会话分桶（2026-11-22 对标 ChatGPT/Cursor）：进入页面先取当前会话的草稿，
    // 切会话 / 退后台 / 退页的写盘接线在下方 LaunchedEffect + DisposableEffect
    var input by remember { mutableStateOf(ChatStateHolder.loadDraft(ChatStateHolder.currentSessionId)) }
    // 快捷指令图标（chip 行）打开 slash 菜单的打点：递增 = 请求展开（见 ChatInputField）
    var slashOpenTick by remember { mutableStateOf(0) }
    var sending by remember { mutableStateOf(false) }
    // ★ 2026-12-04：点停止只是**提出**取消请求（cancel_requested），在途工具可能还要
    //   跑完当前调用。此前点按即 sending=false，界面假装已停，而过程卡还在转 ——
    //   把取消请求当成了取消完成。现在维持 stopping 中间态，等 onResult 落地才复位。
    var stopping by remember { mutableStateOf(false) }
    // ── 草稿分桶接线 ──
    // draftSessionId 记"当前 input 属于哪个会话"：切会话时把 input 存回旧会话、载入新会话的
    // 草稿。不可用 LaunchedEffect 的 onDispose 拿旧 id —— 触发 dispose 时 currentSessionId
    // 已经是新值了，旧 id 只能自己记。
    var draftSessionId by remember { mutableStateOf(ChatStateHolder.currentSessionId) }
    LaunchedEffect(ChatStateHolder.currentSessionId) {
        val newId = ChatStateHolder.currentSessionId
        if (newId != draftSessionId) {
            ChatStateHolder.saveDraft(draftSessionId, input)
            draftSessionId = newId
            input = ChatStateHolder.loadDraft(newId)
        }
    }
    // 退后台 / 退出页面时把当前草稿落盘（App 被杀也不丢打了一半的话）
    DisposableEffect(ctx) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                ChatStateHolder.saveDraft(ChatStateHolder.currentSessionId, input)
            }
        }
        (ctx as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.addObserver(observer)
        onDispose {
            (ctx as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.removeObserver(observer)
            ChatStateHolder.saveDraft(ChatStateHolder.currentSessionId, input)
        }
    }
    // 「思考深度」：auto（默认）/ deep（深度思考）/ off —— 见 ThinkPickPanel 与 KEY_AI_THINK_MODE。
    // 默认 auto：既有安全行为（思考吞输出预算导致工具调用空轮的教训固化在默认档里）。
    var thinkMode by remember { mutableStateOf(readThinkMode(prefs)) }
    // ★ 2a「effort 天花板」（minimal/low/medium/high，默认 high = 不钳）：
    //   用户显式约束压过档位语义 —— 阶段自适应与后续升档机制都不得越过（clampEffort 统一出口）。
    var effortCeiling by remember { mutableStateOf(readEffortCeiling(prefs)) }
    // ★ 2e「单任务预算上限」（手动兜底，0 = 按模型窗口自动派生总闸）：
    //   TokenBudget.taskLevelCap 的 manual 入口；预设档在 ThinkPickPanel 选择。
    var taskTokenCap by remember {
        mutableStateOf(prefs.getLong(KEY_AI_TASK_TOKEN_CAP, 0L))
    }
    // 「拍照问 AI」流程进行中
    var photoAsking by remember { mutableStateOf(false) }
    // 知识库管理弹窗
    var showKbDialog by remember { mutableStateOf(false) }
    var showProactivePanel by remember { mutableStateOf(false) }
    // AI 设置弹窗（AI 服务地址/密钥/模型 + 按键答题开关）
    var showSettings by remember { mutableStateOf(false) }
    // 「过程」区块默认展开（设置页里的「展开过程」，默认开）。
    // 设成状态而不是每次渲染都读 prefs：进入聊天页读一次，设置页关闭后再读一次即可。
    // ★ 它传下去的是**默认值**（不是快照）：卡片里"没被用户单独折过"的那些会实时跟随它，
    //   用户手动折过的那几张保持原样 —— 见 ChatBubble/TraceBlock 的两层状态。
    //   早先 TraceBlock 把这值当初始快照，导致"设置页改了、聊天窗口纹丝不动"（两处控件各说各的）。
    var expandTrace by remember { mutableStateOf(app.chatExpandTraceEnabled) }
    // 清空对话确认弹窗
    var showClearConfirm by remember { mutableStateOf(false) }
    // 会话列表弹窗（多会话：新建 / 切换 / 重命名 / 删除）
    var showSessions by remember { mutableStateOf(false) }
    // 快捷面板（侧边栏）：全页右滑 / 桌宠点击唤起（见 ChatSidePanel）
    var showSidePanel by remember { mutableStateOf(false) }
    // 对话记录图的目标会话（从会话列表进入；null = 未打开）
    var recordsTarget by remember { mutableStateOf<ChatSessionMeta?>(null) }
    // 正在编辑提示词的会话（从会话列表进入）
    var promptTarget by remember { mutableStateOf<ChatSessionMeta?>(null) }
    // 消息级操作弹层（点气泡内「···」触发：复制 / 编辑重发 / 重新生成 / 删除）
    var actionTarget by remember { mutableStateOf<ChatMsg?>(null) }
    // 触感反馈：发送/停止/菜单/建议词等关键动作给一次轻触确认（CompareTo ChatGPT 的做法）
    fun hapticTick() = LabHaptics.tap(ctx)
    // 正在编辑重发的消息（null = 未进入编辑态）。
    // 编辑**就地发生在底部输入框**里，不再弹独立窗口 —— 见 startEdit()
    var editingTarget by remember { mutableStateOf<ChatMsg?>(null) }
    // 进入编辑前的输入框草稿：取消编辑时原样还回去（用户可能正打到一半去点了气泡）
    var draftBeforeEdit by remember { mutableStateOf("") }
    // 进入编辑态时把焦点给输入框（否则键盘不弹，用户还得再点一下输入框）
    val inputFocus = remember { FocusRequester() }

    // ── 供应商 / 思考深度弹出面板 + 输入栏供应商图标 ──────────────
    // 面板互斥（同时只开一块），都以普通卡片形式插在输入栏上方（见 ChatBottomPanels）。
    var showProviderPanel by remember { mutableStateOf(false) }
    var showThinkPanel by remember { mutableStateOf(false) }
    // 从输入栏面板的「管理供应商」进入设置页时直落供应商子页
    var settingsOpenProvider by remember { mutableStateOf(false) }
    // 侧栏底部入口直达插件中心（2026-11-24）：进设置弹窗时直落插件中心子页
    var settingsOpenPluginCenter by remember { mutableStateOf(false) }

    // 使用教学不在代码里自动进入二级页面：AI 设置的子页功能由高亮气泡分页介绍
    // 输入栏「发送给大模型」上拉菜单
    var showAttachSheet by remember { mutableStateOf(false) }
    // 待发送附件（选完先挂在这里，等用户写完问题一起发）
    var pendingFile by remember { mutableStateOf<PickedText?>(null) }
    var pendingImage by remember { mutableStateOf<PickedImage?>(null) }
    var pendingImageThumb by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var readingAttach by remember { mutableStateOf(false) }
    // 上一次真正发出去的附件：失败时不用重新去相册/文件里找一遍（发送失败在 Agent 场景里不罕见）
    var lastFile by remember { mutableStateOf<PickedText?>(null) }
    var lastImage by remember { mutableStateOf<PickedImage?>(null) }
    // 引用：把某条历史消息挂到下一轮当上下文（比"复制再粘贴"少一步，也不会丢原文）
    var quoted by remember { mutableStateOf<ChatMsg?>(null) }
    // ── 生成中发送三选（DSH Go SendMode 借鉴，2026-11-22）──
    // 排队消息队列：本轮回复结束后 FIFO 逐条发出（SendMode.queue）。Lab 引擎（sendAiTextMessage）
    // 不支持生成中注入上下文，没有真 steer——只有 queue + 插话 + interrupt 三态，诚实提供，不放假选项。
    val queuedPrompts = remember { mutableStateListOf<String>() }
    // ── 暂停/恢复（2026-11-22）：长按停止键请求暂停，轮边界挂起后 ──
    // 非空 = 上一轮被暂停：输入栏上方出「已暂停」横幅，恢复 = 重发该轮原文
    // （dispatchAi 原路重派 —— 与「说『继续』」等价但不用打字）。切会话/新建即清。
    var pausedResumeText by remember { mutableStateOf<String?>(null) }
    // 输入区"待发送态"统一跟随会话：切会话 / 新建会话即作废（会话 id 变化触发）。
    // ★ 2026-12-05 交互专项修：这些是 ChatScreen 的无会话 key 的 remember 状态，原先只清了
    //   pausedResumeText，导致 A 会话里引用了消息 / 挂了待发图 / 进了编辑态 / 排了队之后切到 B，
    //   输入栏仍挂着 A 的内容 —— 一点发送就把旧会话的上下文、图片、编辑原文带进 B（串会话）。
    //   草稿分桶（上方 LaunchedEffect）只存取 input 文本，switchTo/newSession 在状态层也够不到
    //   UI 侧这些字段，故在同一个会话 id 监听里一处收口，覆盖侧栏/会话列表/两条新建入口。
    LaunchedEffect(ChatStateHolder.currentSessionId) {
        pausedResumeText = null
        quoted = null
        pendingImage = null
        pendingImageThumb = null
        pendingFile = null
        editingTarget = null
        draftBeforeEdit = ""
        queuedPrompts.clear()
        actionTarget = null
    }
    // 生成中点了发送（有输入）→ 弹「排队 / 停止并发送」选择弹窗
    var showBusySendMenu by remember { mutableStateOf(false) }
    // 输入栏供应商图标显示谁：**本轮实际会用的那家**（分组会话 = 分组模型，未分组/没配 = 在线槽位）。
    // null = 未配置 / 官方档 / 本地模型档 ⇒ 画默认图标。
    var activeProviderId by remember { mutableStateOf<String?>(null) }

    // ⚠️ 声明必须早于用到它的 LaunchedEffect（Kotlin 局部函数不能前向引用）
    fun refreshActiveProvider() {
        val sess = try { app.cxrL } catch (e: Exception) { null }
        // 与主循环同源（getEffectiveChatAiConfig）：否则分组会话里图标画的是全局那家，
        // 与实际打请求的模型对不上（2026-12-13 分组模型修复的显示面）
        val online = sess?.getEffectiveChatAiConfig()
        activeProviderId = online
            ?.takeIf { it.apiKey.isNotBlank() }
            ?.let { com.rokidlab.phone.ai.llm.ProviderCatalog.matchBaseUrl(it.baseUrl)?.id }
    }

    // 放在 LaunchedEffect 里而不是 startEdit 里：requestFocus 要等这一帧重组完成才生效
    LaunchedEffect(editingTarget) {
        if (editingTarget != null) runCatching { inputFocus.requestFocus() }
    }
    // 上下文占用详情弹窗
    var showContextInfo by remember { mutableStateOf(false) }
    /** 执行轨迹视图（§4.3.5）：从上下文面板进入 */
    var showTrace by remember { mutableStateOf(false) }
    // ── 任务计划浮层（2026-10-12 用户要求：计划走**独立底部弹层**）──
    // 入口在输入框上方那一行的最左侧（ChatBubble.PlanChip），完整清单在这里看。
    var planSheetOpen by remember { mutableStateOf(false) }
    // 实时取"最新一版计划"：同 key 覆盖 ⇒ 最后出现的那条就是最新版（生成中的状态更新直接反映）。
    // ★ 任务完成后不再常驻（2026-12-05 用户反馈）：最新一版计划**全部 done** 即视为"无计划"
    //   —— 否则做完任务后计划浮层永远显示那份已完结的旧清单。下一条新任务的计划一出现
    //   （有 pending/in_progress 步骤）就恢复显示；已有浮层由下方 latestPlanStep==null 的
    //   LaunchedEffect 自动收起。
    val latestPlanStep: AgentStep? = ChatStateHolder.messages.asReversed()
        .firstNotNullOfOrNull { m -> m.trace.lastOrNull { it.kind == AgentStep.Kind.PLAN } }
        ?.takeIf { step -> step.planSteps.any { it.status != "done" } }
    // 新计划出现时自动弹出一次；同一份计划的后续更新（步骤标题不变）不重复弹，不打断用户
    var shownPlanSignature by remember { mutableStateOf<String?>(null) }
    val planSignature = latestPlanStep?.planSteps?.joinToString("|") { it.title }
    LaunchedEffect(planSignature) {
        if (planSignature != null && planSignature != shownPlanSignature) {
            shownPlanSignature = planSignature
            planSheetOpen = true
        }
    }
    // 计划从消息流里消失（换/清会话）时把浮层一起收掉，避免它悬在空数据上
    LaunchedEffect(latestPlanStep) {
        if (latestPlanStep == null) planSheetOpen = false
    }
    // 生成期间禁止切/建会话（H1）：在途那一轮会把过程与正文写进"当前会话"，
    // 中途换会话会让它落进别人的记录里。标志同步给 ChatStateHolder（唯一事实来源）。
    LaunchedEffect(sending) { ChatStateHolder.setGenerating(sending) }
    // 「本机模式」开关（不连眼镜也能聊）：状态源是 LabApplication.chatLocalOnlyFlow。
    // 🚨 不能用 remember 快照：折叠/展开自动切换（applyGlassesWearing）发生在 UI
    // 生命周期之外，快照只反映首次组合时的值 —— 2026-12-02 真机：切换成功但
    // 顶栏图标不变。订阅流之后手动/自动两条路径都经 setChatLocalOnlyEnabled 刷新。
    val localOnly = app.chatLocalOnlyFlow.collectAsState().value
    // ── 程序模式：输入直接发给运行中的本地程序（见 InteractiveRunManager）──
    // 最新启动的活跃程序；没有活跃程序时 programMode 自动退回（LaunchedEffect 复位）
    val activeRuns = com.rokidlab.phone.platform.InteractiveRunManager.runs.collectAsState()
    val latestRun = activeRuns.value.lastOrNull { it.alive }
    var programMode by remember { mutableStateOf(false) }
    LaunchedEffect(latestRun) {
        if (latestRun == null) programMode = false
    }
    // 环境音持续录入（顶栏耳朵按钮）：默认关、状态不持久。状态源在协调器（snapshot state），
    // 静默 10s 自动停等后台触发的关闭也会自动反映到 UI，无需手动镜像。
    val ambientActive = runCatching { app.cxrL }.getOrNull()?.ambientListen?.uiActive ?: false
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // ── C2 失败步骤单步重试（2026-12-08）───────────────────────────────
    // 正在重试的步骤 key（非空时该行显示"重试中"且按钮禁用，防连点）。
    var retryingKey by remember { mutableStateOf<String?>(null) }
    /**
     * 失败工具行的「重试」回调：读当前会话事件流 → [StepRetryRunner.retry]（审批+执行+回填）。
     * 结果只写过程卡、不进模型上下文 —— 成功提示里也写明「AI 不会接着往下做」，
     * 避免用户误以为重试后 AI 会继承这一步继续跑（要接着做走整轮「重新生成」）。
     */
    fun retryStep(msgId: Long, step: AgentStep) {
        if (retryingKey != null) return
        retryingKey = step.key
        val records = AgentSessionManager.recordsOf(ctx, ChatStateHolder.currentSessionId)
        scope.launch {
            val label = ctx.getString(R.string.chat_step_manual_retry)
            val outcome = StepRetryRunner.retry(ctx, msgId, step, records, label)
            retryingKey = null
            when (outcome) {
                is StepRetryRunner.Outcome.Ok ->
                    Toast.makeText(ctx, R.string.chat_step_retry_ok, Toast.LENGTH_SHORT).show()
                is StepRetryRunner.Outcome.Failed ->
                    Toast.makeText(ctx, outcome.reason, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 「贴底」目标的**唯一产地**：列表末项（AIUI 演示卡片在场时就是卡片）。
    // ⚠️ 所有贴底滚动（appendMsg / 跟随效应 / 演示卡片出现）必须统一用
    // 「本索引 + 超大偏移（夹到真正的底部）」；只要有一条用"顶对齐到视口顶部"，
    // 当卡片高于剩余空间时两种目标位置不同，流式更新期间视图会在两处来回切换
    // ⇒ 上下跳动（2026-10-10 用户反馈：演示卡片出现时列表跳动）。
    fun bottomIndex(): Int =
        (ChatStateHolder.messages.size - 1 + if (AiuiDemoController.current != null) 1 else 0)
            .coerceAtLeast(0)

    // ── 贴底跟随 ─────────────────────────────────────────────────────
    // 流式回复只把内容追加进最后一条气泡（ChatStateHolder.appendAiDelta，不新增 item），
    // 而 appendMsg 的滚动只在「新增消息」时触发 —— 气泡长出屏幕后视图停在原地，
    // 用户得手动往下翻。这里监听「会话 id + 消息数 + 跟随修订号」：
    //   · 进入/切换会话：无条件定位到最底部（最新消息）；
    //   · 之后内容再增长：仅当**已经贴底**才跟随（用户上翻读历史时不打扰，滚回底部即恢复）。
    // 偏移量取一个远超任何气泡高度的值：scrollToItem 的越界偏移会被夹在列表末尾，
    // 因此无论末条气泡多高都能落到它的**底部**（最新内容），而不是把它的顶部对齐视口。
    var positionedSession by remember { mutableStateOf<String?>(null) }
    // 跟随修订号 = 正文长度 + 过程步骤量。⚠️ 过程（思考/工具步骤）存在 msg.trace 里
    // 而**不在 content 里**：Agent 轮次中「过程」卡是最后一条消息，每个步骤都让它长高
    // 但 content 不变 —— 只盯 content 会漏掉过程增长，表现为"过程在跑、视图停在原地"。
    val followRevision = messages.sumOf { m ->
        m.content.length + m.trace.sumOf { s -> s.title.length + s.detail.length + s.fullText.length }
    }

    // 「是否贴底」只由**用户的滚动手势**改写：手势结束（拖拽/惯性停下）时看当前位置，
    // 在底部 = 保持跟随，不在 = 解除跟随（用户上翻读历史）。
    // ⚠️ 不能拿 canScrollForward 当"是否贴底"的实时判据：跟随把视图钉在列表末尾后，
    // 下一次内容增长立刻让 canScrollForward 变 true —— 那会把"内容又长高了"误判成
    // "用户上翻了"，跟随在第一次溢出后就永久失效（上一版修不掉的根因）。
    // 我们自己的贴底滚动也会走"手势结束"回调，但它停下时就在底部 ⇒ 结果仍是跟随，无需特判。
    var pinnedToBottom by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        var gestureActive = false
        snapshotFlow { listState.isScrollInProgress }.collect { now ->
            if (now) {
                gestureActive = true
            } else if (gestureActive) {
                gestureActive = false
                pinnedToBottom = !listState.canScrollForward
            }
        }
    }

    // ── 贴底滚动唯一出口 ─────────────────────────────────────────────
    // 所有"滚到最新"的动作（appendMsg / 跟随效应 / 回到底部钮 / 演示卡片）统一走这里：
    // 目标 = 末项 + 超大偏移（夹到列表真底，见 bottomIndex 注释）。
    // animated = true 时动画落地后**立刻非动画再夹一次**：animateScrollToItem 的目标按
    // 起飞瞬间的内容高度计算，流式内容在途中增长会让动画停在半空，随后手势钩子看到
    // canScrollForward=true 就把跟随误判成"用户上翻"而解除 —— 消息跟一半停住
    // （2026-10-13 用户报「跟随没有完全到底」）。动画被用户拖拽打断则直接返回，
    // 落点交给手势钩子按用户意图裁定。
    suspend fun stickToBottom(animated: Boolean) {
        if (animated) {
            try {
                listState.animateScrollToItem(bottomIndex(), 1_000_000)
            } catch (_: Exception) {
                return
            }
            // 落地后仅当真的差一截才补夹：静态内容时动画本来就精确落底，
            // 无条件再夹 = 已到底还原地瞬移一次，观感就是"弹一下"
            // （2026-10-13 用户报 AIUI 卡片弹出后跳动）。流式途中增长的情况仍会
            // canScrollForward=true ⇒ 补夹执行，"跟一半停住"的修复不受影响。
            if (!listState.canScrollForward) {
                pinnedToBottom = true
                return
            }
        }
        runCatching { listState.scrollToItem(bottomIndex(), 1_000_000) }
        // 主动贴底后显式保持跟随：若结算瞬间恰有新内容落地，手势钩子可能已把 pinned
        // 翻成 false，这里纠正回来（用户真的上翻走的是拖拽路径，钩子仍会正常关闭）
        pinnedToBottom = true
    }

    // AIUI 卡片落位期间为 true：挂起补钉等其他滚动源，让卡片自己的收敛路径独占滚动
    // （避免多方对同一份高度估算误差重复补偿 ⇒ 跳几下，详见下方补钉注释）。
    var aiuiSettling by remember { mutableStateOf(false) }

    // ── 贴底位置失守补钉 ────────────────────────────────────────────
    // 跟随态下列表"还能往下滚"就立刻重新夹底。会失守的场景全部覆盖：
    //   · 输入区上方任何一行出现/收起（上下文图标、引用条、附件条、程序模式条）挤压视口；
    //   · 键盘开合改变视口；
    //   · LazyColumn 对未测量 item 用估算高度，夹底后 item 实际量出来的高度与估算不符，
    //     位置被修正漂走 —— 夹底"看起来执行了"却差一截（2026-10-13 截图确认：回复结算完，
    //     末条气泡下半截仍被切在屏幕外）。
    // 只在 canScrollForward false→true 翻转时动作：已在底时内容增长会翻转它（夹回），
    // 用户上翻不经过翻转（拖拽开始时就翻转，但 isScrollInProgress 守卫挡住；
    // 惯性停下时已无翻转），手势钩子随后按落点裁定 pinned，不会跟用户抢滚动。
    //
    // ⚠️ aiuiSettling 期间必须让路：AIUI 卡片是新 item、在屏幕外从未被测量，滚到它
    //    必然用**估算高度**算目标 —— 本补钉、stickToBottom 的落地补夹、卡片自己的
    //    滚动动画会对**同一份估算误差各自补偿一次**，叠起来就是"跳几下"
    //    （2026-10-13 用户报）。卡片落位改由下方单条收敛路径负责，这里挂起。
    LaunchedEffect(Unit) {
        var lastCanForward = listState.canScrollForward
        snapshotFlow { listState.canScrollForward }.collect { canForward ->
            val was = lastCanForward
            lastCanForward = canForward
            if (canForward && !was && pinnedToBottom && !listState.isScrollInProgress &&
                !aiuiSettling && messages.isNotEmpty()
            ) {
                stickToBottom(animated = false)
            }
        }
    }

    LaunchedEffect(ChatStateHolder.currentSessionId, messages.size, followRevision) {
        if (messages.isEmpty()) {
            // 清屏后列表清空：贴底状态复位。否则清屏前用户上翻过（pinned=false）时，
            // 空屏上会残留"回到底部"悬浮钮（空列表无底可回，按钮毫无意义）。
            pinnedToBottom = true
            return@LaunchedEffect
        }
        val sessionId = ChatStateHolder.currentSessionId
        if (positionedSession != sessionId) {
            // 进入/切换会话：无条件定位到最底部并保持跟随
            stickToBottom(animated = false)
            positionedSession = sessionId
        } else if (pinnedToBottom && !listState.isScrollInProgress) {
            // 用户手势进行中不抢滚动（拖拽/惯性时贴底会打架）；手势结束由上面的监听
            // 按最终位置重新裁定是否继续跟随
            stickToBottom(animated = false)
        }
    }

    // ── 新消息入场动画 ─────────────────────────────────────────────
    // 只对「刚新增的那一条」做一次淡入+上移：记住上次的条数，进入页面/切会话不重放。
    // ⚠️ 不能按 msg.id 是否"见过"判断 —— 切会话回放历史时全是"没见过的 id"，会全体重放。
    var lastMsgCount by remember { mutableStateOf(-1) }
    var appearId by remember { mutableStateOf(0L) }
    LaunchedEffect(messages.size) {
        if (lastMsgCount in 1 until messages.size) {
            messages.lastOrNull()?.let { appearId = it.id }
        }
        lastMsgCount = messages.size
    }

    // ── AI 产出文件 → 聊天里的文件卡 ─────────────────────────────────
    // 容器写完盘由 ShellToolProvider 做「执行前后目录 diff」并推过来（见 LabFileOutputs）。
    // 注册在聊天页：没人看聊天时 sink 为空、静默丢弃 —— 这不是"丢数据"，
    // 文件本来就在磁盘上，卡片只是**这次会话里的可见性**。
    // ⚠️ 必须声明在 scope 之后（局部变量不能前向引用）。
    DisposableEffect(Unit) {
        com.rokidlab.phone.ai.LabFileOutputs.setSink { files ->
            // 回调来自工具线程：写 Compose 状态列表必须切主线程
            scope.launch {
                files.forEach { f ->
                    when (f.kind) {
                        // 图片：复用已有的图片卡（全屏预览 + 下载都是现成的）
                        com.rokidlab.phone.ai.OutputKind.IMAGE -> ChatStateHolder.addImage(
                            isUser = false,
                            imageUrl = "file://" + f.path,
                            caption = f.name,
                            turn = AgentSessionManager.currentTurn(),
                        )

                        // 文本 / 音视频：文件卡（音视频由卡片内部自动分流到播放器）
                        else -> ChatStateHolder.addFile(
                            isUser = false,
                            path = f.path,
                            name = f.name,
                            chars = f.chars,
                            caption = ctx.getString(R.string.chat_file_produced_caption),
                            turn = AgentSessionManager.currentTurn(),
                        )
                    }
                }
            }
        }
        onDispose { com.rokidlab.phone.ai.LabFileOutputs.setSink(null) }
    }

    // ── 附件（给大模型文件 / 图片）──────────────────────────────────
    // 选完不立刻发：挂成「待发送附件」，等用户写完问题一起发（见 PendingAttachBar）。
    // ⚠️ 必须声明在 scope 之后（Kotlin 局部变量/函数不能前向引用）。
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // 类型闸门放在**读之前**：模型只能读文本，PDF/Word/压缩包解出来是乱码，
        // 发过去只会得到一段莫名其妙回答（用户会以为 AI 坏了）。当场说清楚"这类读不了"。
        val name = ChatAttachments.displayName(ctx, uri)
        val mime = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
        if (!ChatAttachments.isTextLike(name, mime)) {
            val ext = ChatAttachments.extOf(name).uppercase().ifBlank { name }
            Toast.makeText(
                ctx,
                ctx.getString(R.string.chat_attach_file_unsupported, ext),
                Toast.LENGTH_LONG,
            ).show()
            return@rememberLauncherForActivityResult
        }
        readingAttach = true
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching { ChatAttachments.readText(ctx, uri) }.getOrNull()
            }
            readingAttach = false
            if (picked == null) {
                Toast.makeText(ctx, ctx.getString(R.string.chat_attach_read_failed), Toast.LENGTH_SHORT).show()
            } else {
                pendingFile = picked
            }
        }
    }
    // 拍照：自己给一个可写 Uri（缺省 EXTRA_OUTPUT 时相机只回一张缩略图，发给模型等于没给）
    var cameraUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = cameraUri
        cameraUri = null
        if (!ok || uri == null) return@rememberLauncherForActivityResult
        readingAttach = true
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching { ChatAttachments.readImage(ctx, uri) }.getOrNull()
            }
            readingAttach = false
            if (picked == null) {
                Toast.makeText(ctx, ctx.getString(R.string.chat_attach_image_failed), Toast.LENGTH_SHORT).show()
            } else {
                pendingImage = picked
                pendingImageThumb = withContext(Dispatchers.IO) {
                    runCatching {
                        // 缩略图走采样解码（M12）：用户选图/拍照原图可能是 4000×3000（≈48MB
                        // ARGB_8888），全量解码正是华为 P20 上 ChatImageCache OOM 的同款路径；
                        // 1024 上限对气泡缩略图绰绰有余（ChatAttachments 上传前另做压缩）。
                        decodeSampledBitmap(
                            java.io.File(picked.fileUrl.removePrefix("file://")),
                            CHAT_THUMB_MAX_PX,
                        )
                    }.getOrNull()
                }
            }
        }
    }
    fun launchCamera() {
        val uri = ChatAttachments.newCameraOutput(ctx) ?: run {
            Toast.makeText(ctx, ctx.getString(R.string.chat_attach_image_failed), Toast.LENGTH_SHORT).show()
            return
        }
        cameraUri = uri
        // 走系统标准拍照契约（ACTION_IMAGE_CAPTURE）：由系统解析默认相机，
        // 不写死任何品牌包名；无相机应用时 launch 抛异常，这里显式提示而不是静默失败。
        runCatching { cameraLauncher.launch(uri) }.onFailure { e ->
            Log.w(TAG, "launch system camera failed: ${e.javaClass.simpleName}: ${e.message}")
            cameraUri = null
            Toast.makeText(ctx, ctx.getString(R.string.chat_camera_unavailable), Toast.LENGTH_SHORT).show()
        }
    }
    // 图片选择也走 OpenDocument（而不是 GetContent）：只有它支持**多 MIME 数组**，
    // 这样才能把可选范围收窄到"真能解码的格式"；GetContent 只吃单个 MIME 字符串，
    // 只能传 `image/*`，会把 heic/svg 这类解不出来的也放进来。
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        readingAttach = true
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching { ChatAttachments.readImage(ctx, uri) }.getOrNull()
            }
            readingAttach = false
            if (picked == null) {
                Toast.makeText(ctx, ctx.getString(R.string.chat_attach_image_failed), Toast.LENGTH_SHORT).show()
            } else {
                pendingImage = picked
                pendingImageThumb = withContext(Dispatchers.IO) {
                    runCatching {
                        // 缩略图走采样解码（M12）：用户选图/拍照原图可能是 4000×3000（≈48MB
                        // ARGB_8888），全量解码正是华为 P20 上 ChatImageCache OOM 的同款路径；
                        // 1024 上限对气泡缩略图绰绰有余（ChatAttachments 上传前另做压缩）。
                        decodeSampledBitmap(
                            java.io.File(picked.fileUrl.removePrefix("file://")),
                            CHAT_THUMB_MAX_PX,
                        )
                    }.getOrNull()
                }
            }
        }
    }
    // 上下文占用：消息列表变化或「本轮回答结束」时重算 —— recordTurn 发生在回答结束之后，
    // 所以 sending 由 true 变回 false 也算一个刷新触发点，否则进度条会慢一整轮。
    // 位置必须在 sending 声明之后（这里），放在消息列表旁边会读不到它。
    // contextRefresh：上下文面板里点「立即压缩」后手动触发重算 —— 压缩**不改消息列表**，
    // 前两个 key 都不会变，不补一个计数器的话面板会停在压缩前的数字上。
    var contextRefresh by remember { mutableStateOf(0) }
    val contextUsage = remember(messages.size, sending, contextRefresh) {
        runCatching { AgentSessionManager.contextUsage(ctx) }.getOrNull()
    }
    // 设置页关闭后重读一次：
    //  ①「展开过程」是设置页里的开关，改完回来要立刻生效；
    //  ② 设置页里的「清空全部会话记忆」**不改消息列表** —— 上面 remember 的三个 key 一个都不变，
    //    不补这次重算，进度条会停在清空前的数字上（用户会以为没清干净）。
    // ⚠️ 必须写在 contextRefresh 声明之后：Kotlin 局部变量不能前向引用。
    LaunchedEffect(showSettings) {
        if (!showSettings) {
            expandTrace = app.chatExpandTraceEnabled
            contextRefresh++
            // ③ 设置页里可能换了供应商，输入栏那个供应商图标跟着换
            refreshActiveProvider()
        }
    }

    // 同步 AI 配置到会话（兼容旧版 deepseek_key 迁移：只回填在线槽位 Key，不影响本地模型模式）
    LaunchedEffect(Unit) {
        try {
            val session = app.cxrL
            val online = session.getOnlineAiConfig()
            if (online.apiKey.isBlank() && savedKey.isNotBlank()) {
                session.backfillOnlineApiKey(savedKey)
            }
        } catch (e: Exception) {
            Log.e(TAG, "cxrL not ready", e)
        }
    }

    // 离开乐奇聊天页（切换页签 / 系统返回）＝ 退出助手：停眼镜端播报 + 取消在跑的 Lab 请求。
    //
    // 为什么补这一处：本页是助手的唯一入口，而页面由 StoreHomeScreen 的
    // AnimatedContent(targetState = currentPage) 承载 —— 切走即销毁本组合。
    // 此前只有「停止按钮 / 眼镜端双击 / 会话 cleanup」三条路会停播报，
    // 从本页退出（页签切换、系统返回）**一条都不走**：2026-09-21 实测用户在播报中途退出，
    // 眼镜侧既无 `Received tts_stop` 也无 ABORT 标记，语音一路播到自然结束。
    //
    // 与「停止按钮」同语义：abortCurrentAi() = bump 代际（在跑的请求自弃）+ 下发 tts_stop。
    // 必须放后台线程：sendCustomCmd 是跨进程调用，主线程里做会卡帧。
    DisposableEffect(Unit) {
        onDispose {
            // ★ 审计修 2026-10-26：页面销毁时上方 LaunchedEffect(sending) 只是被取消，
            //   generating 标志残留 true ⇒ 全 App 会话结构操作被静默禁用。
            //   这里直接主线程补置 false（onDispose 本就在主线程组合线程执行）。
            ChatStateHolder.setGenerating(false)
            runCatching {
                val sess = app.cxrL
                scope.launch(Dispatchers.IO) { sess.abortCurrentAi() }
            }.onFailure { Log.w(TAG, "onDispose stop glasses speech failed", it) }
        }
    }

    // ── 首次进入乐奇：检测通知权限（状态栏音乐播放器 / 眼镜歌词 / 定时提醒依赖它）──
    // App 启动时已统一请求过一次（无上下文，易被拒）；这里是带用途说明的二次机会，只主动弹一次。
    var showNotifPermDialog by remember { mutableStateOf(false) }
    // 系统权限弹窗已拒过一次：确认按钮从「去开启」切换为「去系统设置开启」
    // （POST_NOTIFICATIONS 被拒过后再次请求，多数 ROM 直接回调拒绝不再弹系统框）
    var notifPermNeedSettings by remember { mutableStateOf(false) }
    fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun openAppNotificationSettings() {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { Log.w(TAG, "open notification settings failed", it) }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showNotifPermDialog = false
            prefs.edit().putBoolean(KEY_NOTIF_PERM_PROMPTED, true).apply()
        } else {
            // 留在说明框，确认按钮切换为跳系统设置
            notifPermNeedSettings = true
        }
    }

    LaunchedEffect(Unit) {
        if (!hasNotificationPermission() && !prefs.getBoolean(KEY_NOTIF_PERM_PROMPTED, false)) {
            showNotifPermDialog = true
        }
    }

    fun appendMsg(
        isUser: Boolean,
        content: String,
        isStatus: Boolean = false,
        turn: Int? = null,
        failed: Boolean = false,
    ) {
        ChatStateHolder.add(isUser, content, isStatus, turn = turn, failed = failed)
        scope.launch { stickToBottom(animated = true) }
    }

/**
     * 切思考深度：mode 串 + 旧布尔两键同步写。
     * 下游统一读 getThinkMode()（mode 串优先）；旧布尔只留作老版本迁移兼容。
     */
    fun setThinkMode(mode: String) {
        thinkMode = mode
        prefs.edit()
            .putString(KEY_AI_THINK_MODE, mode)
            .putBoolean(KEY_AI_THINKING, mode == ThinkingPolicy.MODE_DEEP)
            .apply()
        Log.i(TAG, "AI thinking mode = $mode")
    }

    /** ★ 2a 切 effort 天花板：仅写 mode 串键（无旧布尔包袱）；下游统一经 clampEffort 消费 */
    fun setEffortCeiling(effort: String) {
        effortCeiling = ThinkingPolicy.normalizeCeiling(effort)
        prefs.edit()
            .putString(KEY_AI_EFFORT_CEILING, effortCeiling)
            .apply()
        Log.i(TAG, "AI effort ceiling = $effortCeiling")
    }

    /** ★ 2e 切单任务预算上限（0 = 回落自动派生）；与主循环读同键 chat_prefs */
    fun setTaskTokenCap(cap: Long) {
        taskTokenCap = cap
        prefs.edit()
            .putLong(KEY_AI_TASK_TOKEN_CAP, cap)
            .apply()
        Log.i(TAG, "AI task token cap = $cap")
    }

    // ── 供应商 / 思考深度弹出面板 + 输入栏供应商图标 ──────────────
    // 面板互斥（同时只开一块），都以普通卡片形式插在输入栏上方（见 ChatBottomPanels）。
    // 状态与 refreshActiveProvider 声明在本文件靠前处（局部函数不能前向引用）。
    //
    // ★ 2026-12-13 用户实测（第二次）：「我进新分组后下面的还是全局的模型」。
    //   上一版把口径改成了 getEffectiveChatAiConfig（分组压全局），但**触发时机**没跟着改：
    //   仍然只有「App 启动 / 设置页关闭 / 面板换供应商」三处会刷新，而「切会话」
    //   （包括从会话列表点进分组、从分组名右侧箭头进入该组对话）不在其中 ——
    //   于是图标停在进组之前算出的结果（全局那家）上。数据层与主循环都是对的
    //   （AiTurnPreparation:133 用的就是分组模型），纯粹是这行少了键。
    //
    // 键 = 图标真正依赖的两件快照状态，不要退回 Unit：
    //   · currentSessionId 变 ⇒ 换会话 ⇒ 所属分组可能变（进组/出组/切到别组的会话）；
    //   · groups 变 ⇒ 在当前分组里改了专属模型（setGroupModel 换掉整条 meta）⇒ 同组也须重算。
    // 两者都是 Compose 快照状态（ChatStateHolder:85 / :94），在这里读即被订阅；
    // ChatGroupMeta 是 data class，列表按结构相等比较，不会因为每次重组新建 List 就重复触发。
    LaunchedEffect(
        ChatStateHolder.currentSessionId,
        ChatStateHolder.groups.toList(),
    ) { refreshActiveProvider() }

    /**
     * 刚收尾那一轮的**轮号 + token 成本**，一起落到那条 AI 消息上。
     *
     * ★ 为什么必须用 [turnBefore] 闸门，而不是直接读"最近一轮"：
     *   不是每一轮都会进事件流 —— 拍照答题与定时自主任务传 `recordHistory = false`
     *   （一次性问答，不该挤占主对话上下文），它们**没有轮号**。此时"最近一轮"仍然是
     *   **上一轮**，直接读到就会把上一轮的东西贴到这条回复上：
     *   用量变成错误信息（写"输入 0"比不写更糟），**轮号更危险** —— 它会让人在会话记录图里
     *   点"编辑/删除"时改到**另一条消息**上（用户改一条、动的是别的，静默且不可逆）。
     *   ⇒ 轮号没涨 = 这一轮不在事件流里 ⇒ 返回 null，视图显示"用量未知"且只给复制。
     *   闸门的方向是**宁可说不知道，也不给错数字/错映射**。
     *
     * 读的是事件流的**缓存投影**（同上方的 `contextUsage`），主线程调用没问题；
     * 打成聊天记录文件的那次读盘只发生在投影失效后的第一次。
     *
     * ⚠️ 声明位置必须在 [dispatchAi] **之前**：Kotlin 的局部函数不能前向引用。
     */
    fun currentTurnStamp(turnBefore: Int): TurnStamp? {
        val snap = runCatching { AgentSessionManager.contextUsage(ctx).lastTurn }.getOrNull() ?: return null
        if (snap.turn <= turnBefore) return null
        return TurnStamp(
            turn = snap.turn,
            usage = MsgUsage(
                inputTokens = snap.inputTokens,
                outputTokens = snap.outputTokens,
                promptCacheHitTokens = snap.promptCacheHitTokens,
                modelCalls = snap.modelCalls,
                elapsedMs = snap.elapsedMs,
            ),
            partial = snap.partial,
        )
    }

    /**
     * 实际发起一轮 AI 请求（用户气泡与会话记忆的预处理由调用方负责）。
     *
     * 从 [send] 里拆出来是因为「重新生成」「编辑重发」要复用整条请求链路，
     * 但各自的预处理不同：前者不动气泡，后者要先用新内容替换掉旧的那条。
     *
     * @param turnBefore 发起**之前**的轮号（调用方在加用户气泡之前取，见 [currentTurnStamp]）。
     *   由调用方传入而不是在这里取：调用方添加用户消息时需要知道"这一轮会是几号"，
     *   而 `beginTurn` 是在服务层异步执行的 —— 轮号是 `turnBefore + 1`，只能在派发前定下。
     */
    fun dispatchAi(
        text: String,
        turnBefore: Int,
        /** 随本轮一起注入的额外上下文（当前用于「用户上传的文件」正文） */
        contextText: String? = null,
        /** 多模态图片（JPEG base64，不带 data: 前缀） */
        imageBase64: String? = null,
    ) {
        // ★ 2026-10-18 复审修：门禁与各入口同源 —— 只查 sending 挡不住拍照答题期
        //   （photoQuizActive）的并发派发，重演 H1。isGenerating() = generating || 答题中。
        if (sending || ChatStateHolder.isGenerating()) return
        sending = true
        stopping = false
        val session = try {
            app.cxrL
        } catch (e: Exception) {
            Log.e(TAG, "cxrL not initialized", e)
            null
        }
        if (session == null) {
            sending = false
            appendMsg(false, ctx.getString(R.string.chat_send_failed), failed = true)
            return
        }
        // sendAiTextMessage 内含多次 Thread.sleep + join（最长可阻塞 30s），
        // 必须在后台线程执行，否则阻塞主线程导致 ANR/闪退
        scope.launch(Dispatchers.IO) {
            try {
                session.sendAiTextMessage(
                    text,
                    contextText = contextText,
                    imageBase64 = imageBase64,
                    // 保留回复文字在眼镜上的显示：不发 TTS_AudioFinished（避免官方会话
                    // 在长语音播完前被 AudioFinishedHandler→startNewTalk 重置清屏）
                    skipTtsAudioFinished = true,
                    onResult = { success, err ->
                        // onResult 由会话层 runOnUiThread 回调，已在主线程
                        // 到这里才真正落地（cancelled），停止中间态随之一并复位
                        sending = false
                        stopping = false
                        // 宠物结果姿态（dsh SUCCESS→review / ERROR→failed）：静默中止不发信号
                        if (success || !err.isNullOrBlank()) PetTurnSignal.report(success)
                        // ★ 暂停命中（2026-11-22）：不出失败气泡，改出「已暂停」横幅
                        //   （恢复入口在其上，恢复 = 重发该轮原文）。此轮的半截正文已由
                        //   会话层落盘为 INTERRUPTED 轮，无需在这里收尾。
                        val wasPaused =
                            !success && err == com.rokidlab.phone.domain.AI_PAUSE_RESULT
                        if (wasPaused) {
                            pausedResumeText = text
                        }
                        // 用户停止/被新请求抢占时 success=false 且 err=null：静默，不显示失败气泡
                        else if (!success && !err.isNullOrBlank()) {
                            appendMsg(
                                false,
                                ctx.getString(R.string.chat_reply_failed) + ": $err",
                                failed = true,
                            )
                        }
                        // DSH Go 排队发送借鉴（2026-11-22）：本轮结束（成功/失败/被抢占）后，
                        // 排队队首自动开新轮（FIFO 一轮一条，不合并 —— 排队语义 = 各自成独立轮）；
                        // 剩余条目留在排队条上，等这一轮的 onResult 继续消化。
                        // 放在失败气泡之后 → 气泡顺序正确；
                        // 被停止（err=null）也照发 —— 「排队」语义就是一定会发，想全停点排队条上的取消。
                        // ⚠️ 暂停（PAUSE_RESULT）例外：用户要的是"停下来"，继续自动开轮
                        //   与暂停意图正面相悖 —— 排队条留在原地，恢复后再手动消化。
                        if (!wasPaused) {
                            val q = queuedPrompts.removeFirstOrNull()
                            if (q != null) {
                                val qb = AgentSessionManager.currentTurn()
                                appendMsg(true, q, turn = qb + 1)
                                dispatchAi(q, qb)
                            }
                        }
                        // 「过程」卡片的收尾已由会话层统一负责（sendAiTextMessage 入口包装 onResult +
                        // 抢占/中止两处兜底），此处不再重复 —— 见 AiConversationService.setAgentTraceSink
                    },
                    onReply = { reply ->
                        // 流式 onDelta 已边生成边显示，此处用完整回复修正最后一条 AI 消息并落盘；
                        // 若流式未触发（如兜底路径）则 finalizeLastAi 内部会新增一条。
                        // 用量与轮号一起落在这条消息上（onReply 在子线程，读事件流缓存投影即可）
                        // ★ 2026-10-17 审计修：去掉 scope.launch —— 页面组合一销毁 scope 即
                        //   取消，launch 静默永不执行（答案蒸发同族缺陷）。finalizeLastAi
                        //   内部 runOnMain 自行切主线程。
                        val stamp = currentTurnStamp(turnBefore)
                        ChatStateHolder.finalizeLastAi(reply, stamp?.usage, stamp?.turn, stamp?.partial ?: false)
                    },
                    onDelta = { delta ->
                        // 流式增量：边生成边显示（appendAiDelta 内部 runOnMain 切主线程）
                        ChatStateHolder.appendAiDelta(delta)
                    },
                    // 不传 onTrace：「过程」（思考中 / 调用了哪个工具 / 结果如何）走 App 级全局
                    // 汇聚点（LabApplication.setCxrL 里注册），与眼镜语音/拍照答题共用同一条通路。
                    // 曾按调用逐条传参，结果漏掉眼镜语音那条入口 —— 过程通道不该靠"记得传"。
                    // 本会话的附加提示词：每轮现读（用户在设置里改了/切了会话，下一句就生效）
                    sessionPrompt = ChatStateHolder.currentSessionPrompt(),
                )
            } catch (e: Exception) {
                // 异常路径必须复位 sending，否则发送按钮永久卡死
                Log.e(TAG, "sendAiTextMessage crashed", e)
                scope.launch {
                    sending = false
                    stopping = false
                    PetTurnSignal.report(false)
                    ChatStateHolder.finishTrace(failed = true)
                    appendMsg(
                        false,
                        ctx.getString(R.string.chat_reply_failed) + ": ${e.message}",
                        failed = true,
                    )
                }
            }
        }
    }

    /**
     * 编辑重发：用新内容替换那条用户消息，并清掉它之后的所有内容（回退重来）。
     *
     * 截断后必须 [AgentSessionManager.dropLastTurn]，让记忆与被截断的 UI 历史保持一致 ——
     * 否则接下来这一轮会把已经不存在的旧对话带给模型。
     *
     * ⚠️ 声明位置必须在 [send] **之前**：Kotlin 的局部函数不能前向引用
     * （同文件里 `send` 要调它、它又要调 `dispatchAi`，所以只能排在 `dispatchAi` 和 `send` 之间）。
     */
    fun resendEdited(target: ChatMsg, newText: String) {
        // ★ 2026-10-18 复审修：截断/改轮号前先挡住答题期，防止半套变更落盘（同 dispatchAi 门禁）
        if (sending || ChatStateHolder.isGenerating()) {
            // 2026-10-29 同审计修：菜单点「编辑重发」被吞同样零反馈，指路停止按钮
            Toast.makeText(ctx, R.string.chat_generating_gate_hint, Toast.LENGTH_SHORT).show()
            return
        }
        val text = newText.trim()
        if (text.isBlank()) return
        // 轮号同样要在做任何改动**之前**取（它必须反映"派发前的状态"）
        val turnBefore = AgentSessionManager.currentTurn()
        // ⚠️ 2026-10-09：事件流的同步作废已并入 `truncateFrom`（按被截断那条的轮号
        //  作废该轮及其之后）。原先这里额外调 `dropLastTurn()`，但它只切**最后一轮**，
        //  与 truncateFrom 砍掉"全部后续轮"的口径不一致 —— 切少了，模型仍引用旧上下文。
        ChatStateHolder.truncateFrom(target.id)
        appendMsg(true, text, turn = turnBefore + 1)
        dispatchAi(text, turnBefore)
    }

    /**
     * 带附件发送：图片走多模态分片、文件正文注入上下文（两者可同时带）。
     *
     * 几个刻意的取舍：
     *  - **图 + 文**：用户只选了图没写字时补一句默认提问，否则模型收到一张图却没有指令
     *    （「这是什么」这种默认语在多数模型上比空文本稳）。
     *  - **文件不塞进气泡正文**：几万字往气泡里一放，聊天列表就没法看了；正文只进上下文，
     *    气泡里显示"📄 文件名"级别的说明（用户仍能从附件条看到自己发了什么）。
     *  - **发完即清附件状态**，但把这一份记到 [lastFile]/[lastImage] —— 失败时面板里有
     *    「重发上次附件」一键还原，不用再翻一次相册/文件管理器。
     *
     * ⚠️ 必须声明在 [send] **之前**（Kotlin 局部函数不能前向引用）。
     */
    fun sendWithAttachments() {
        // ★ 2026-10-18 复审修：加气泡/清附件状态前先挡住答题期（同 dispatchAi 门禁）
        if (sending || ChatStateHolder.isGenerating()) {
            // 2026-10-29 同审计修：附件发送被吞零反馈，指路停止按钮
            Toast.makeText(ctx, R.string.chat_generating_gate_hint, Toast.LENGTH_SHORT).show()
            return
        }
        val img = pendingImage
        val file = pendingFile
        val quote = quoted
        val typed = input.trim()
        val text = typed.ifBlank {
            when {
                img != null -> ctx.getString(R.string.chat_attach_image_default_ask)
                file != null -> ctx.getString(R.string.chat_attach_file_default_ask)
                quote != null -> ctx.getString(R.string.chat_quote_only_send)
                else -> ""
            }
        }
        if (text.isBlank()) return
        val turnBefore = AgentSessionManager.currentTurn()
        // 气泡：图片消息用图片卡片（caption = 用户文字，**带轮号** ⇒ 也能编辑重发）；
        // 文件消息用文件卡（只读，正文在磁盘上）；引用消息用文字气泡
        when {
            img != null -> ChatStateHolder.addImage(true, img.fileUrl, text, turn = turnBefore + 1)
            file != null && file.savedPath != null -> ChatStateHolder.addFile(
                isUser = true,
                path = file.savedPath,
                name = file.name,
                chars = file.text.length,
                caption = text,
                turn = turnBefore + 1,
            )

            else -> appendMsg(true, text, turn = turnBefore + 1)
        }
        // 上下文：文件正文 + 引用原文（都走同一个「额外上下文」槽位，服务层会与知识库结果合并）
        val context = buildString {
            file?.let {
                append(ctx.getString(R.string.chat_attach_context_header, it.name) + "\n" + it.text)
                // 文件在 Lab 共享盘的副本路径（2026-12-19 与图片附件同口径）：
                // 后续轮次让容器工具直接处理这个文件时用得上，不用再让模型把正文手写出去。
                it.labPath?.let { lab -> append("\n（该文件的 Lab 副本路径：$lab；run_shell 等容器内工具可直接读写它）") }
            }
            quote?.let {
                if (isNotEmpty()) append("\n\n")
                append(ctx.getString(R.string.chat_quote_context_header))
                append("\n")
                append(it.content)
            }
        }.ifBlank { null }
        lastFile = file
        lastImage = img
        pendingImage = null
        pendingImageThumb = null
        pendingFile = null
        quoted = null
        input = ""
        // 模型可见文本带上图片本地路径（气泡已用原始 text 加过，这里只影响发给模型的内容）：
        // 模型看得见 base64 载荷、却不知道图落在哪 —— 于是"HUD 用这张图"时它只能给
        // 「重画矢量图 / 找外部 URL」两条弯路（2026-10-21 用户实测）。带上 file:// 路径后，
        // hud_image 等接受本地路径的工具可直接引用；路径随用户消息进历史，后续轮也能引用。
        // 2026-12-19 补容器路径：上传图同时镜像到了共享盘，run_shell/ffmpeg 等容器内工具
        // 只认 /mnt/lab 坐标系，宿主 file:// 路径在容器里是死路 —— 两份路径各归各用。
        val modelText = if (img != null) {
            val labNote = img.labPath?.let {
                "；容器内路径：$it（run_shell、ffmpeg 等**容器内**工具处理这张图时用这个路径）"
            } ?: ""
            text + "\n（刚发送图片的本地路径：${img.fileUrl}；要把这张图用于 HUD、按图做主题配色等场景时，直接把这个路径传给接受本地路径的工具，如 hud_image 或 make_theme；用户说「图片当壁纸」时给 make_theme 传 wallpaper=true）$labNote"
        } else {
            text
        }
        dispatchAi(modelText, turnBefore, contextText = context, imageBase64 = img?.base64Jpeg)
    }

    /**
     * 聊天里说「运行」→ 直接执行会话里最近一个可运行代码块（免点运行键、零 token）。
     * 返回 false = 不是运行指令 / 没有可运行代码块 ⇒ 照常走 AI 派发，不劫持正常对话
     * （"运行"也可能是想让 AI 用 run_shell 干活 —— 没有代码块时不拦）。
     * 用户消息 turn=null（同程序模式先例，不进 AI 事件流）；启动成功自动进程序模式，
     * 后续聊天输入即直发程序 stdin。脚本封装与运行键共用 [buildRunScript]，行为完全一致。
     */
    fun tryRunLastCode(text: String): Boolean {
        if (!isRunIntent(text)) return false
        val block = findLastRunnableCode(ChatStateHolder.messages) ?: return false
        val runnable = CodeLanguage.support[block.lang] ?: return false
        appendMsg(true, text)
        input = ""
        val label = block.lang.uppercase()
        val script = buildWebAppScript(ctx, runnable, block.code)
        // 桌面窗口库（tkinter/pygame/…）：容器无显示服务器，直接拦截给引导
        if (looksLikeDesktopGui(block.code) && runnable != CodeLanguage.Runnable.HTML) {
            Toast.makeText(ctx, R.string.chat_code_gui_unsupported, Toast.LENGTH_LONG).show()
            return true
        }
        // 常驻网页服务（remi/flask/…）与 HTML 页面：走 WebPreviewManager + 聊天页预览条
        // （成功 Toast 由 startAsWebPreview 内部统一弹；这里只补失败提示）
        if (looksLikeWebApp(block.code) || runnable == CodeLanguage.Runnable.HTML) {
            startAsWebPreview(ctx, scope, script) { res ->
                if (!res.ok) {
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.chat_code_launch_failed, res.stderrTail(3)),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            return true
        }
        scope.launch(Dispatchers.IO) {
            // ★ 审计修 2026-10-26：原来回调读闭包 rid（start 返回后才赋值），回调先触发时
            //   读到 null ⇒ 成功启动也被误报"启动失败"，且 finishRunCard 被跳过、
            //   过程面板的转圈点永停 RUNNING。改用回调自带的 finishedRun 定位卡片。
            val rs = com.rokidlab.phone.platform.InteractiveRunManager.start(ctx, script, label) { r, finishedRun ->
                scope.launch(Dispatchers.Main) {
                    if (finishedRun == null) {
                        // 没起来（环境忙等）：onFinished 无论成败都会回调，把原因弹出来
                        Toast.makeText(
                            ctx,
                            ctx.getString(R.string.chat_code_launch_failed, r.failure ?: "unknown"),
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        val body = finishedRun.output.value
                        val tail = r.failure ?: ctx.getString(R.string.chat_code_exit, r.code)
                        ChatStateHolder.finishRunCard(finishedRun.id, body, tail)
                    }
                }
            }
            withContext(Dispatchers.Main) {
                if (rs != null) {
                    ChatStateHolder.addRunCard(rs.id, label)
                    programMode = true
                }
            }
        }
        return true
    }

    /** 发送输入框内容（回车 / 发送按钮）。编辑态下发送 = 编辑重发 */
    fun send() {
        val target = editingTarget
        // 编辑重发不带附件/引用（改的是历史里那条文字）；附件只在"新发一条"时生效
        if (target == null && (pendingFile != null || pendingImage != null || quoted != null)) {
            sendWithAttachments()
            return
        }
        val text = input.trim()
        if (text.isEmpty()) return
        // ── 程序模式：输入直接发给运行中的本地程序 ──
        // 不调 dispatchAi ⇒ 不开轮、不进事件流（用户消息 turn=null，同拍照答题先例）；
        // 程序输出经 InteractiveRunManager → 运行卡片消息实时回显。
        // ⚠️ 故意放在 sending 检查**之前**：AI 正在回复时也可以继续跟程序交互（互不干扰）。
        // 2026-12-10 修「输入后没反应」：程序被空闲看狗杀掉（等输入 60s 静默即结束）后
        // programMode 还挂着，用户输入会静默落到普通 AI 发送——观感是"打字给程序没反应"。
        // 现在显式提示一次并复位，随后消息照常走 AI（用户至少知道发生了什么）。
        if (programMode && com.rokidlab.phone.platform.InteractiveRunManager.latestActive == null) {
            programMode = false
            Toast.makeText(ctx, R.string.chat_program_ended_hint, Toast.LENGTH_LONG).show()
        }
        val runTarget = if (programMode) com.rokidlab.phone.platform.InteractiveRunManager.latestActive else null
        if (runTarget != null) {
            appendMsg(true, text)
            runTarget.writeLine(text)
            input = ""
            return
        }
        if (sending || ChatStateHolder.isGenerating()) {
            // DSH Go 插话体系借鉴（2026-11-22）：生成中发送不再干等 Toast（原提示「先点停止」），
            // 直接弹「排队 / 停止并发送」选择。能走到这里输入必非空（send() 开头已 return）。
            showBusySendMenu = true
            return
        }
        // ── 计划模式（v12）：/plan 是「开关 + 可选任务」的指令，不再灌固定提示词 ──
        //  · 裸 /plan（或点菜单里的计划模式项）：只切换当前会话的只读期模式位，不发消息；
        //    用户接着直接打自己的任务即可。旧版灌一段空泛提示词发出去，空会话里模型
        //    只能回「没说清楚要做什么」。
        //  · /plan <任务>：开启计划模式并把 <任务> 本身发出去（带空格时 slashActive 为
        //    false，菜单已收起，不会和补全互相干扰）。
        //  ⚠️ 放在「/」快捷指令精确匹配之前：/plan 不在本地化标签表之外另开一套，两处共用
        //    R.string.chat_slash_cmd_plan。
        val planLabel = ctx.getString(R.string.chat_slash_cmd_plan)
        val planToggle = text == "/plan" || text == planLabel
        val planWithTask = text.startsWith("/plan ")
        if (planToggle || planWithTask) {
            val task = if (planWithTask) text.removePrefix("/plan ").trim() else ""
            val curSid = ChatStateHolder.currentSessionId
            val sid = if (curSid.isNotBlank() && ChatStateHolder.sessions.any { it.id == curSid }) {
                curSid
            } else {
                ChatStateHolder.newSession()
            }
            if (task.isEmpty()) {
                val on = !ChatStateHolder.sessionPlanMode(sid)
                ChatStateHolder.setSessionPlanMode(sid, on)
                input = ""
                hapticTick()
                Toast.makeText(
                    ctx,
                    ctx.getString(
                        if (on) R.string.chat_plan_mode_on_toast else R.string.chat_plan_mode_exited_toast,
                    ),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            ChatStateHolder.setSessionPlanMode(sid, true)
            input = task
            hapticTick()
            Toast.makeText(ctx, ctx.getString(R.string.chat_plan_mode_on_toast), Toast.LENGTH_SHORT).show()
            return send()
        }
        // ── 「/」快捷指令：输入**精确等于**指令名时直接执行（底部菜单点选的同义路径）──
        // 只认精确匹配：用户真要发以 / 开头的普通消息（如「/usr/bin 是什么」）不会被误拦。
        // ⚠️ 放在 programMode 分流**之后**：程序模式下输入归运行中的程序，斜杠指令不抢。
        // ⚠️ /总结 用「灌入提示词后重入 send()」，不把轮号/气泡/派发那三行复制一遍 ——
        //    复制的代价是将来改发送主路径时这里会静默漂移（turn 取号不变式见下方注释）。
        when (text) {
            ctx.getString(R.string.chat_slash_cmd_new) -> {
                input = ""
                queuedPrompts.clear()
                pausedResumeText = null // 暂停横幅属于旧会话的轮，换会话即作废
                ChatStateHolder.newSession()
                return
            }
            ctx.getString(R.string.chat_slash_cmd_clear) -> {
                input = ""
                if (ChatStateHolder.hasClearableContent()) showClearConfirm = true
                else Toast.makeText(ctx, ctx.getString(R.string.chat_slash_clear_empty), Toast.LENGTH_SHORT).show()
                return
            }
            ctx.getString(R.string.chat_slash_cmd_temp) -> {
                input = ""
                val on = ChatStateHolder.toggleCurrentSessionNoMemory()
                hapticTick()
                Toast.makeText(
                    ctx,
                    ctx.getString(if (on) R.string.chat_temp_on_toast else R.string.chat_temp_off_toast),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            ctx.getString(R.string.chat_slash_cmd_summary) -> {
                input = ctx.getString(R.string.chat_slash_summary_prompt)
                return send()
            }
        }
        if (target != null) {
            editingTarget = null
            draftBeforeEdit = ""
            input = ""
            resendEdited(target, text)
            return
        }
        // ── 说「运行」：直接跑最近一个可运行代码块（免点运行键、零 token）──
        if (tryRunLastCode(text)) return
        // 轮号必须在加气泡**之前**取：这一轮会是 turnBefore + 1（beginTurn 在服务层异步执行）
        val turnBefore = AgentSessionManager.currentTurn()
        appendMsg(true, text, turn = turnBefore + 1)
        input = ""
        dispatchAi(text, turnBefore)
    }

    /**
     * 重新生成（检查点回溯，2026-11-22 对标 Codex/DSH 的 rewind）：用它前面的那条用户提问
     * 重新问一次，这条之后的全部内容一并回退。
     *
     * 与旧版的差别：不再限定"最后一条 AI 消息" —— 中间历史的 AI 气泡同样可以回溯。
     * 语义是"从这一轮起重来"：事件流按旧轮号作废，模型上下文与 UI 保持一致。
     *
     * ★ P2b（2026-12-08）：旧回答**不再删除** —— [ChatStateHolder.beginRegeneration]
     *   把它归档进这条消息的 [ChatMsg.versions]，新一版流式写回同一条消息，
     *   气泡下方出现 ‹N/N› 翻页器（对标 ChatGPT）。
     *   同时丢掉会话记忆里的这些轮 —— 否则模型会在上下文里看到自己**上一版答案**，
     *   结果要么照抄要么刻意绕开，都不是"重新生成"该有的行为。
     */
    fun regenerate(msg: ChatMsg) {
        // ★ 2026-10-18 复审修：先挡住答题期 —— 否则 deleteMessage 被门禁静默拦下后，
        //   setMessageTurn 仍会照改轮号并落盘、dispatchAi 又放行，重演 H1（审计遗留缺口）。
        if (sending || ChatStateHolder.isGenerating()) {
            // 2026-10-29 同审计修：「重新生成」被吞零反馈，指路停止按钮
            Toast.makeText(ctx, R.string.chat_generating_gate_hint, Toast.LENGTH_SHORT).show()
            return
        }
        val list = ChatStateHolder.messages
        val idx = list.indexOfFirst { it.id == msg.id }
        if (idx < 0) return
        val ask = list.take(idx).lastOrNull { it.isUser && !it.isStatus } ?: return
        val turnBefore = AgentSessionManager.currentTurn()
        // 2026-11-22 回溯化 + P2b 版本化：旧回答归档进原消息（不删），其后内容一并回退；
        // 新轮号直接写回复用消息 —— 收尾判据按轮号认领它，正文/过程不会另起新气泡脱钩。
        ChatStateHolder.beginRegeneration(msg.id, turnBefore + 1)
        // 复用原来那条用户消息 ⇒ 把它的轮号改成新的一轮：不然记录图里这一轮的用户消息
        // 永远找不到（它的旧轮号已作废），"编辑/删除"会退化到只给复制。
        ChatStateHolder.setMessageTurn(ask.id, turnBefore + 1)
        dispatchAi(ask.content, turnBefore)
    }

    /**
     * 进入编辑态：把这条用户消息放进**底部输入框**改。
     *
     * ★ 为什么不再弹独立对话框（用户明确要求）：编辑重发与"重新说一遍"是**同一次输入动作**，
     *   另开一个窗口意味着用户要在两个文本框之间切；更糟的是弹窗会盖住上下文 ——
     *   而用户恰恰是**看着上下文**才决定要改哪一句的。
     *
     * 进入前会暂存当前草稿（[draftBeforeEdit]），取消时原样还回去：用户可能正打到一半
     * 才去点了气泡，直接清空输入框等于把没发出去的内容弄丢了。
     */
    fun startEdit(target: ChatMsg) {
        if (sending) return
        if (editingTarget == null) draftBeforeEdit = input
        editingTarget = target
        input = target.content
    }

    /** 退出编辑态并恢复进入前的草稿 */
    fun cancelEdit() {
        editingTarget = null
        input = draftBeforeEdit
        draftBeforeEdit = ""
    }

    /** 复制消息正文到剪贴板 */
    fun copyText(text: String) {
        if (text.isBlank()) return
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("leqi", text))
            Toast.makeText(ctx, ctx.getString(R.string.chat_msg_copied), Toast.LENGTH_SHORT).show()
        }.onFailure { Log.w(TAG, "copy failed", it) }
    }

    /**
     * 这条 AI 消息能否「重新生成」（检查点回溯）。
     *
     * 2026-11-22 起不再限定"最后一条"：只要轮号已记录（[ChatMsg.turn] 非空 ——
     * 插话气泡 / 程序模式消息没进事件流，回溯没有意义）且它前面存在一条用户提问
     * （重新生成的语义就是"用原提问重问"），中间历史同样支持 ——
     * [regenerate] 会把这条之后的内容一并回退。
     */
    fun canRewind(msg: ChatMsg): Boolean {
        if (msg.isUser || msg.isStatus || msg.turn == null) return false
        val idx = ChatStateHolder.messages.indexOfFirst { it.id == msg.id }
        if (idx < 0) return false
        return ChatStateHolder.messages.take(idx).any { it.isUser && !it.isStatus }
    }

    /**
     * 拍照问 AI：眼镜拍照（本机模式则调手机相机自动拍）→ 本地 OCR 识别题目文字 →
     * 知识库检索（RAG）→ AI 生成答案。
     * 复用会话层 startPhotoAsk 公共流程（手机按钮 / 镜腿按键共用入口）。
     *
     * @param localJpeg 本机模式已拍到并压缩好的 JPEG（非本机/首次点击传 null）
     */
    fun askPhotoAi(localJpeg: ByteArray? = null) {
        if (photoAsking) return
        if (localJpeg == null && localOnly) {
            // 本机模式没有眼镜：Camera2 自动拍（打开预览→对焦稳定→自动快门，无需手动点）；
            // 权限被拒/相机不可用时 PhoneCameraCapture 内部自动回退系统相机。品牌无关。
            scope.launch {
                val outcome = withContext(Dispatchers.IO) { PhoneCameraCapture.capture(ctx) }
                when (outcome) {
                    is PhoneCameraCapture.Outcome.Captured -> askPhotoAi(outcome.jpeg)
                    PhoneCameraCapture.Outcome.Cancelled,
                    PhoneCameraCapture.Outcome.Busy -> Unit
                    PhoneCameraCapture.Outcome.NoCamera ->
                        Toast.makeText(ctx, ctx.getString(R.string.chat_camera_unavailable), Toast.LENGTH_SHORT).show()
                    is PhoneCameraCapture.Outcome.Failed ->
                        Toast.makeText(ctx, outcome.reason, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        val session = try {
            app.cxrL
        } catch (e: Exception) {
            Log.e(TAG, "cxrL not initialized", e)
            null
        }
        if (session == null) {
            appendMsg(false, ctx.getString(R.string.chat_photo_failed), isStatus = true)
            return
        }
        photoAsking = true
        val onStageCb: (Int) -> Unit = { resId ->
            // ★ 流程状态进「过程」面板（2026-10-10），不再是对话气泡 ——
            //   它回答的是"App 正在做什么"，不该占对话流的位置。
            val text = ctx.getString(resId)
            val terminal = PhotoQuizFlow.isTerminalStage(resId)
            if (terminal) {
                // 终态显式结清那颗转圈点，否则它会留到本轮收尾才消失。
                // ⚠️ 失败要画成 FAILED：绿勾会让用户以为照片处理好了（撒谎比不显示更糟）
                ChatStateHolder.finishStatusTrace(text, ok = false)
                photoAsking = false
            } else {
                ChatStateHolder.updateStatusTrace(text)
            }
        }
        val onTextCb: (String) -> Unit = { text -> appendMsg(true, text) }
        val onReplyCb: (String) -> Unit = { reply ->
            // ★ App 级落地（2026-10-17 修「过程走完但没回复」主根因）：
            //   旧写法 scope.launch{ … } 把答案绑死在聊天页生命周期上 —— 切走
            //   Tab 即取消，launch 静默永不执行；而过程卡由 App 级 trace sink
            //   收尾，于是只剩过程、没有答案。finalizeTraceReply 内部 runOnMain
            //   自行切主线程，不再需要（也不能再依赖）页面级 scope。
            photoAsking = false
            ChatStateHolder.finalizeTraceReply(reply)
        }
        val onStageTextCb: (String) -> Unit = { text -> ChatStateHolder.updateStatusTrace(text) }
        val started = if (localJpeg != null) {
            session.startPhotoAskWithImage(localJpeg, onStageCb, onTextCb, onReplyCb, onStageTextCb)
        } else {
            session.startPhotoAsk(onStageCb, onTextCb, onReplyCb, onStageTextCb)
        }
        // ★ 2026-10-17 审计修：start 被让位（AI 忙 / 已在答题中）时**不会调用任何回调**，
        //   photoAsking 必须自行复位 —— 改造前这里永真，按钮从此被
        //   `if (photoAsking) return` 静默吞掉（镜腿在别的 Tab 触发过答题后，
        //   聊天页按钮就点不动了，且 UI 上没有任何视觉态）。
        if (!started) photoAsking = false
    }

    // 注册「拍照问 AI」默认 UI 回调：镜腿按键触发的 startPhotoAsk（无显式回调）
    // 也展示流程气泡、识别文字与最终答案到聊天界面。
    DisposableEffect(Unit) {
        try {
            app.cxrL.setPhotoAskUiCallbacks(
                onStage = { resId ->
                    // 同手机按钮入口：流程状态进过程面板（见上）
                    val text = ctx.getString(resId)
                    val terminal = PhotoQuizFlow.isTerminalStage(resId)
                    if (terminal) {
                        ChatStateHolder.finishStatusTrace(text, ok = false)
                        photoAsking = false
                    } else {
                        ChatStateHolder.updateStatusTrace(text)
                    }
                },
                onText = { text -> appendMsg(true, text) },
                onReply = { reply ->
                    // 同手机按钮入口：App 级落地，不依赖页面 scope（见上）
                    photoAsking = false
                    ChatStateHolder.finalizeTraceReply(reply)
                },
                onStageText = { text -> ChatStateHolder.updateStatusTrace(text) },
            )
        } catch (e: Exception) {
            Log.e(TAG, "cxrL not ready", e)
        }
        // ★ 2026-10-17 审计修：离开页面时**还原** App 级默认回调。增强回调捕获了
        //   Activity 与组合状态，不还原就会成为"最后一任"回调 —— 既泄漏一个
        //   Activity，也让"页面级覆盖 App 级"这个结构残留（今天修掉的答案
        //   蒸发 bug 正是这个结构的极端形态）。
        onDispose {
            try {
                app.cxrL.resetPhotoAskUiCallbacks()
            } catch (e: Exception) {
                Log.e(TAG, "resetPhotoAskUiCallbacks failed", e)
            }
        }
    }

    /**
     * 眼镜语音这一轮的「派发前轮号」。
     *
     * 眼镜语音不是界面发起的，拿不到 [dispatchAi] 里那样的局部变量，所以用一个可变的记住值：
     * ASR 文字回调（`onText`）发生在 `sendAiTextMessage` **之前**，也就是轮次开始之前
     * （`AiConversationService.dispatchGlassesAsrText` 的顺序保证了这一点），在那里记下正好。
     */
    val glassesTurnMark = remember { java.util.concurrent.atomic.AtomicInteger(0) }

    // 注册眼镜端语音对话（唤醒词 ASR）默认 UI 回调：把眼镜上的提问与 Lab 回复同步到聊天窗口。
    LaunchedEffect(Unit) {
        try {
            app.cxrL.setGlassesAiUiCallbacks(
                onText = { text ->
                    glassesTurnMark.set(AgentSessionManager.currentTurn())
                    appendMsg(true, text)
                },
                // 合并进本轮那条带「过程」卡片的 AI 消息（而不是另起一条）：眼镜语音的过程
                // 与回答因此落在同一个气泡组里，和打字路径的观感一致
                onReply = { reply ->
                    val stamp = currentTurnStamp(glassesTurnMark.get())
                    ChatStateHolder.finalizeTraceReply(reply, stamp?.usage, stamp?.turn, stamp?.partial ?: false)
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "cxrL not ready", e)
        }
    }

    // 左边缘右滑唤起侧栏（2026-11-21，对齐 dsh 侧栏手势）：整页包一层 Box，左缘
    // 16dp 隐形热区监听右滑——独立热区不占布局、不干扰列表滚动，只吃从左缘起的横向拖动
    Box(modifier = Modifier.fillMaxSize()) {
    // 聊天背景层（2026-11-23 壁纸通道）：无壁纸 = 原纯色 BrewBg；有壁纸 = 降采样图片 +
    // 阅读保护 scrim（压暗一层，气泡文字仍可读）。壁纸经 WallpaperStore 管理。
    ChatWallpaperLayer()
    // 主题环境层（2026-11-23 主题改造）：激活主题时叠加六边形网格漂移 + 标记色呼吸辉光
    // （双层反向漂移 = 时间视差）。无主题时不画任何东西，观感零变化。
    ThemeAmbientLayer()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .navigationBarsPadding(),
    ) {
        ChatHeader(
            onOpenSettings = { showSettings = true },
            onToggleLocalOnly = {
                // 立即落盘 + 更新内存标志（开关按「每次发送时读取」，下一句就生效）。
                // 2026-11-27 需求5：切换内部还会完全断开 / 重建眼镜端链路（见
                // LabApplication.setChatLocalOnlyEnabled）—— 开本机 = 停保活 + 停 ASR 桥 +
                // cleanup 断 CXR；关本机 = 重新拉起眼镜端 RokidLink 并重启 ASR 桥。
                // 顶栏图标不在这里手动赋值：setChatLocalOnlyEnabled 内部经
                // chatLocalOnlyFlow 广播，collectAsState 自动刷新（与折叠自动切换同路）。
                app.setChatLocalOnlyEnabled(!localOnly)
            },
            onClearChat = {
                if (ChatStateHolder.hasClearableContent()) showClearConfirm = true
            },
            onToggleAmbient = {
                // 环境音持续录入：状态源是协调器 uiActive（snapshot state），
                // 开/关成功与否都由协调器自己写状态，UI 自动重组（静默自动停同款路径）。
                // 开启要下发 CXR 指令（蓝牙半开时可能阻塞），放 IO 线程。
                val session = runCatching { app.cxrL }.getOrNull()
                if (ambientActive) {
                    session?.ambientListen?.stopContinuous("chat header")
                } else {
                    scope.launch(Dispatchers.IO) {
                        session?.ambientListen?.startContinuous("chat header")
                    }
                }
            },
            ambientActive = ambientActive,
            localOnly = localOnly,
            sessionTitle = currentSessionTitle,
            onOpenSessions = { showSessions = true },
            revealState = revealState,
        )

        // 手机端 AIUI 演示卡片是否在场（`open_aiui_app(target=phone)` 触发的 UI 副作用）。
        // 在这里读一次快照状态，让整个对话页随它重组 —— 卡片本身是消息列表里的一项，
        // 不在这里读的话 LazyColumn 的 item 集合不会跟着变。
        val aiuiDemoShowing = AiuiDemoController.current != null

        // 气泡喇叭点播：云萌音色 = 手机出声（VoiceBroadcast）；默认音色 = 眼镜端离线 TTS。
        // 🚨 本机模式（chatLocalOnlyEnabled，折叠自动切入时 keepCxrLink=true 保留 SDK 链路）
        // 下默认音色的 tts_play 照样送达眼镜出声 —— 与「本机模式 = 眼镜不参与」冲突
        // （2026-12-02 真机 20:33:51 实测）。本机模式回落手机系统 TTS（LocalTts），
        // 云萌音色 VoiceBroadcast 本来就只播手机、无需分流。
        // 再点同一条 = 停止。高亮状态在播完/停止后自动恢复。
        var speakingMsgId by remember { mutableStateOf<Long?>(null) }
        fun speakMsg(msg: ChatMsg) {
            if (speakingMsgId == msg.id) {
                VoiceBroadcast.cancel()
                LocalTts.stop()
                if (!app.chatLocalOnlyEnabled) {
                    runCatching { app.cxrL }.getOrNull()?.stopTtsOnGlass()
                }
                speakingMsgId = null
                return
            }
            val voiceId = VoicePrefs.voiceId
            speakingMsgId = msg.id
            val text = msg.content
                .replace(Regex("[*_`#>]"), "")
                .trim()
            scope.launch(Dispatchers.IO) {
                if (app.chatLocalOnlyEnabled && voiceId.isBlank()) {
                    // 本机模式 + 默认音色：眼镜不出声，回落手机系统 TTS
                    // （引擎懒初始化，首点未 ready 时返回 false 但文本已排队，ready 自动补播）
                    val ok = LocalTts.speak(ctx, text)
                    if (ok) delay((text.length * 260L + 1200L).coerceIn(1500L, 30_000L))
                } else if (voiceId.isBlank()) {
                    // 默认音色：眼镜端离线 TTS（播放时长未知，按字数估时后清高亮）
                    val session = runCatching { app.cxrL }.getOrNull()
                    val ok = session != null &&
                        runCatching { session.sendTtsToGlass(text) == 0 }.getOrDefault(false)
                    if (ok) delay((text.length * 260L + 1200L).coerceIn(1500L, 30_000L))
                } else {
                    VoiceBroadcast.broadcast(text, voiceId, rate = VoicePrefs.rate)
                }
                withContext(Dispatchers.Main) {
                    if (speakingMsgId == msg.id) speakingMsgId = null
                }
            }
        }

        // 卡片排在最后一条消息下方，出现时很可能落在屏幕外 —— 滚到底把它露出来，
        // 否则用户的观感是"说了演示，屏幕上什么都没有"。
        // ⚠️ 目标必须与贴底跟随一致（bottomIndex + 超大偏移 = 夹到列表真底）：
        //   原先滚到 messages.size 是"卡片顶对齐视口顶"，卡片高于剩余空间时与跟随
        //   效应的位置不同，流式更新期间两处来回切 ⇒ 上下跳动（2026-10-10 用户报）。
        LaunchedEffect(aiuiDemoShowing) {
            if (!aiuiDemoShowing) return@LaunchedEffect
            // 卡片落位的**唯一收敛路径**（不走 stickToBottom，避开它的落地补夹；
            // 落位期间 aiuiSettling 挡住补钉，避免三方对同一估算误差各补一次 ⇒ 跳几下）：
            //   ① 动画冲到底 —— 卡片此时在屏幕外、用的是估算高度，落点可能差一截；
            //   ② 等一帧让 LazyColumn 把卡片真正测量出来；
            //   ③ 用真实高度精确夹底（位移只剩 ① 的估算误差，通常很小）。
            aiuiSettling = true
            try {
                runCatching { listState.animateScrollToItem(bottomIndex(), 1_000_000) }
                withFrameNanos { }
                runCatching { listState.scrollToItem(bottomIndex(), 1_000_000) }
                withFrameNanos { }   // 让夹底结果稳定一帧，再放开其他滚动源
            } finally {
                aiuiSettling = false
            }
            pinnedToBottom = true
        }

        if (messages.isEmpty() && !aiuiDemoShowing) {
            // 空状态欢迎页（对标专业 Agent 的首屏引导）：问候 + 场景建议词。
            // 建议词点击即发送 —— 专业产品的做法（填入再等用户按发送，转化率反而低）。
            // 长按可自定义（2026-10-13 用户要求）：自定义文案存 prefs（chat_suggest_<i>），
            // 清空并确定 = 恢复默认，不另做重置入口。
            val defaultSuggestions = listOf(
                stringResource(R.string.chat_suggest_schedule),
                stringResource(R.string.chat_suggest_weather),
                stringResource(R.string.chat_suggest_music),
                stringResource(R.string.chat_suggest_note),
                stringResource(R.string.chat_suggest_translate),
                stringResource(R.string.chat_suggest_joke),
            )
            // 自定义覆盖层：null = 该槽位用默认；保存在对话框确定时落 prefs + 刷状态
            var suggestOverrides by remember {
                mutableStateOf(
                    List(defaultSuggestions.size) { i -> prefs.getString(KEY_SUGGEST_PREFIX + i, null) },
                )
            }
            fun saveSuggestion(index: Int, text: String) {
                val trimmed = text.trim().take(30)
                prefs.edit().putString(KEY_SUGGEST_PREFIX + index, trimmed.ifEmpty { null }).apply()
                suggestOverrides = suggestOverrides.toMutableList().also {
                    it[index] = trimmed.ifEmpty { null }
                }
            }
            // 正在自定义的建议词下标（null = 未打开编辑框）
            var editSuggest by remember { mutableStateOf<Int?>(null) }
            val suggestions = List(defaultSuggestions.size) { i ->
                suggestOverrides[i] ?: defaultSuggestions[i]
            }
            // 空对话也要能看到桌宠（2026-11-20 用户反馈）：Column 外包一层 Box，
            // 桌宠常驻右下角（与有消息分支同一挂法）。
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // 全页右滑唤起侧栏（与有消息分支同款）
                    .pointerInput(Unit) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f },
                            onHorizontalDrag = { change, amount ->
                                if (amount > 0) total += amount else total = 0f
                                change.consume()
                            },
                            onDragEnd = { if (total > 80f) showSidePanel = true },
                        )
                    },
            ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                // ── 主题图标（2026-11-23 主题改造）：中央图标 = 激活主题的包图标，
                //    宽 = 屏宽 2/3（Contain 不裁切）；点击循环切换整套主题（配色/壁纸/
                //    桌宠联动，见 ThemeStore.activateBundle），单主题点击重激活并提示。
                //    无主题 / 图标未解出 / 解码失败 → 回落原桌宠头像样式（下方分支）。
                var themes by remember { mutableStateOf<List<ThemeProfile>>(emptyList()) }
                LaunchedEffect(Unit) {
                    PetSkinStore.loadActive(ctx)
                    themes = withContext(Dispatchers.IO) {
                        runCatching { ThemeStore.list(ctx) }.getOrDefault(emptyList())
                    }
                }
                val activeTheme = themes.firstOrNull { it.id == BrewThemeManager.activeCustomId }
                var themeIcon by remember(activeTheme?.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
                // mark 徽章优先于包图标（2026-11-24 多皮肤拆包）：mark 才是主题身份标识，
                // 中央大图展示它（48px 矢量按 640px contain 栅格化，缩放不糊）；没有 → iconPath
                LaunchedEffect(activeTheme?.id, activeTheme?.markPath, activeTheme?.iconPath) {
                    themeIcon = (activeTheme?.markPath ?: activeTheme?.iconPath)?.let { p ->
                        withContext(Dispatchers.IO) { ThemeStore.decodeIcon(p, 640) }
                    }
                }
                val icon = themeIcon
                if (icon != null) {
                    // ── 主题 hero 块（2026-11-24 补全，DSH .eva-hero 泛化）：
                    //    主题定义了 heroTitle → mark 徽章与主标题底对齐一行（徽章在左）、
                    //    副标题宽字距强调色小字在下方；点击整块循环切换皮肤。
                    //    没定义 → mark 徽章独占 2/3 宽（原行为）。
                    //    其他主题没有 hero 字段自然走徽章独占分支，行为完整 ──
                    val heroWidthDp = LocalConfiguration.current.screenWidthDp * 2 / 3
                    Column(
                        modifier = Modifier
                            .width(heroWidthDp.dp)
                            .combinedClickable(
                                onClick = {
                                    hapticTick()
                                    // 循环切换：当前激活主题的下一个（idx=-1 时落到首个）
                                    val idx = themes.indexOfFirst { it.id == BrewThemeManager.activeCustomId }
                                    val next = themes[(idx + 1).mod(themes.size)]
                                    ThemeStore.activateBundle(ctx, next)
                                    scope.launch {
                                        themes = withContext(Dispatchers.IO) { ThemeStore.list(ctx) }
                                    }
                                    Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.chat_theme_switched, next.name),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val heroTitle = activeTheme?.heroTitle
                        if (heroTitle == null) {
                            Image(
                                bitmap = icon.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxWidth(),
                                contentScale = ContentScale.Fit,
                            )
                        } else {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Image(
                                    bitmap = icon.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.size(44.dp),
                                    contentScale = ContentScale.Fit,
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = heroTitle,
                                    color = BrewTextBright,
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.Black,
                                    lineHeight = 34.sp,
                                )
                            }
                            activeTheme?.heroSubtitle?.let { sub ->
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = sub,
                                    color = BrewChat,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 3.sp,
                                )
                            }
                        }
                    }
                } else {
                    // 2026-11-23：欢迎页图标回落 = 桌宠头像（当前激活皮肤的 idle 帧）；
                    // 没装皮肤时回落 SmartToy 机器人（主题图标解出前的短暂帧也走这里）——
                    // 必须与默认桌宠（ChatPet 无皮肤回落）同一个图标，不能一边闪电一边机器人。
                    LaunchedEffect(Unit) { PetSkinStore.loadActive(ctx) }
                    val skin = PetSkinStore.activeSkin
                    var face by remember(skin?.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
                    LaunchedEffect(skin?.id) {
                        face = skin?.idlePath?.let { decodePetAvatar(it) }
                    }
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(28.dp))
                            .background(BrewChat),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (face != null) {
                            Image(
                                bitmap = face!!.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.size(56.dp),
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Filled.SmartToy,
                                contentDescription = null,
                                tint = BrewBg,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    text = stringResource(R.string.chat_welcome_title),
                    color = BrewTextBright,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.chat_empty_hint),
                    color = BrewMuted,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
                // 快捷回复开关（2026-12-09 用户要求，「AI 设置 → 快捷回复」）：
                // 关掉时连同上方 20dp 间隔一起藏，避免留一段空白。读的是 LabApplication 的
                // MutableState —— 设置页改完当场生效，不用退出重进。
                if (app.chatSuggestionsEnabled.value) {
                    Spacer(Modifier.height(20.dp))
                    suggestions.chunked(2).forEachIndexed { rowIdx, rowItems ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            rowItems.forEachIndexed { colIdx, s ->
                                val index = rowIdx * 2 + colIdx
                                WelcomeSuggestion(
                                    text = s,
                                    enabled = !sending,
                                    onClick = {
                                        hapticTick()
                                        input = s
                                        send()
                                    },
                                    onLongClick = {
                                        hapticTick()
                                        editSuggest = index
                                    },
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }

                // 长按自定义建议词：清空并确定 = 恢复默认（见 saveSuggestion）
                editSuggest?.let { idx ->
                    var draft by remember(idx) { mutableStateOf(suggestions[idx]) }
                    BrewDialog(
                        onDismiss = { editSuggest = null },
                        title = stringResource(R.string.chat_suggest_edit_title),
                        iconVector = Icons.Filled.Lightbulb,
                        color = BrewCoral,
                    ) {
                        BrewDialogContent {
                            OutlinedTextField(
                                value = draft,
                                onValueChange = { draft = it },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.chat_suggest_edit_hint),
                                color = BrewMuted,
                                fontSize = 11.sp,
                            )
                        }
                        BrewDialogActions {
                            BrewDialogButton(
                                text = stringResource(R.string.chat_common_cancel),
                                onClick = { editSuggest = null },
                                color = BrewMuted,
                            )
                            Spacer(Modifier.width(8.dp))
                            BrewDialogButton(
                                text = stringResource(R.string.chat_common_confirm),
                                onClick = {
                                    hapticTick()
                                    saveSuggestion(idx, draft)
                                    editSuggest = null
                                },
                                color = BrewCoral,
                            )
                        }
                    }
                }
            }
                // 空对话分支的桌宠：与有消息分支同款（可全屏拖动 / 点击开侧边栏）。
                // 「插件桌宠」开关语义（2026-11-22 用户定调）：开 = 显示宠物（插件宠物优先，
                // 插件无 overlay 内容时回落原生）；关 = 宠物整个不显示（原生也藏）
                if (DshPetOverlayState.liveEnabled && !DshPetOverlayState.overlayHasContent) ChatPet(
                    busy = sending,
                    waitingForUser = PetTurnSignal.waitingConfirm,
                    onClick = {
                        hapticTick()
                        showSidePanel = true
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 8.dp, bottom = 8.dp),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // 全页右滑唤起侧栏（2026-11-22 用户要求）：水平拖拽与 LazyColumn
                    // 垂直滚动分轴竞争（Compose 手势系统按主导轴自动分流），
                    // 竖滑滚列表、横滑开侧栏；贴右缘 24dp 内起滑会被系统返回手势吃掉，
                    // 从页面中部起滑无此问题
                    .pointerInput(Unit) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f },
                            onHorizontalDrag = { change, amount ->
                                if (amount > 0) total += amount else total = 0f
                                change.consume()
                            },
                            onDragEnd = { if (total > 80f) showSidePanel = true },
                        )
                    },
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    // 水平 16dp：与顶栏、输入区统一（UI-DESIGN.md §1.4「页面水平 padding 16dp」），
                    // 三处各写一个数字是这类"看起来差一点"的根源
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(messages, key = { it.id }) { msg ->
                        BubbleAppear(fresh = msg.id == appearId) {
                            ChatBubble(
                                msg,
                                // P1-8：半截回复的气泡内轻量标记（事件流 TurnEndReason 派生）
                                partial = msg.partial,
                                // nerv 排版（2026-11-24 多皮肤拆包）：主题 layoutStyle=="nerv" 时
                                // 用户气泡直角+左色条、标题竖条、引用条、渐变分隔线
                                nerv = nervLayout,
                                onActions = { actionTarget = msg },
                                // AI 回复气泡右下角喇叭 = 点播本条内容（云萌手机播 / 默认眼镜 TTS）
                                onSpeak = if (!msg.isUser && !msg.isStatus) {
                                    { speakMsg(msg) }
                                } else {
                                    null
                                },
                                speaking = speakingMsgId == msg.id,
                                // 用户发言**点一下就是编辑重发**（以前要先点「···」再选「编辑重发」）：
                                // 用户对一条自己说过的话最常做的动作就是"改一下再说一遍"。
                                // 发送中不给点 —— 编辑重发会截断历史，与在飞的请求冲突。
                                // 正文在 SelectionContainer 里（长按走"选字"），所以这里只挂单击，不挂长按。
                                onClickUser = if (msg.isUser && !msg.isStatus && !sending) {
                                    { startEdit(msg) }
                                } else {
                                    null
                                },
                                expandTrace = expandTrace,
                                // 失败提示条：气泡内一键重试（复用「重新生成」链路）
                                onRetry = if (msg.failed) {
                                    { regenerate(msg) }
                                } else {
                                    null
                                },
                                // 版本翻页（P2b ‹N/N›）：仅 AI 回复且存在重新生成的历史版本
                                onSwitchVersion = if (!msg.isUser && msg.versions.isNotEmpty()) {
                                    { ChatStateHolder.switchVersion(msg.id, it) }
                                } else {
                                    null
                                },
                                // C2 失败步骤单步重试：只有只读工具的失败行会显示按钮（ChatBubble 内判定）
                                onRetryStep = { step -> retryStep(msg.id, step) },
                                retryingKey = retryingKey,
                                // 第十二批：插件回合尾巴 seat 的挂载判据 ——
                                // AI 消息 + 该条不是正在流式的那条（= 这一轮已收尾）
                                isLatestTurn = !msg.isUser && msg.turn != null &&
                                    (!sending || msg.id != messages.lastOrNull()?.id),
                                // 计划入口不在气泡里了（移到输入框上方那一行的 PlanChip，见下方）
                            )
                        }
                    }
                    // AIUI 演示卡片：排在消息流末尾 = AI 那条回复的正下方。它是工具触发的
                    // UI 副作用（见 AiuiDemoController），**不进消息历史**，不在演示时零节点。
                    if (aiuiDemoShowing) {
                        item(key = "aiui-demo") { AiuiDemoCard() }
                    }
                }
                // 「回到底部」钮（2026-11-22 用户确认保留）：在此行**居中**（两侧等重 Spacer），
                // 翻历史时出现，点击回底并恢复粘底。
                // 桌宠：右下角常驻入口（可全屏拖动避让；点击开侧边栏）；
                // 开关语义同左侧：开且无插件内容 → 原生；关 → 藏
                if (DshPetOverlayState.liveEnabled && !DshPetOverlayState.overlayHasContent) ChatPet(
                    busy = sending,
                    waitingForUser = PetTurnSignal.waitingConfirm,
                    onClick = {
                        hapticTick()
                        showSidePanel = true
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 8.dp, bottom = 8.dp),
                )
            }
        }

        // 输入框上方那一行（2026-10-12 用户要求）：两个**图标并列**
        //   左 = 任务计划（恒常可见，点开计划浮层）
        //   右 = 上下文占用（原先是细长条，已去掉 —— 占用高低改由图标颜色表达）
        //   中 = 「回到底部」钮（2026-11-22 用户指出两侧 Spacer 的"剩余空间居中"≠屏幕居中，
        //        改为 Box 内 align(Center) 悬浮，真正落在屏幕中轴）
        Box(
            modifier = Modifier
                .fillMaxWidth()
                // 固定行高（2026-11-22 用户反馈"按钮出现时往上弹一下"）：
                // 按钮悬浮不占流式空间，但 Box 高度会随按钮可见从 26dp 跳到 32dp，
                // 把输入区顶得一弹。min=32dp 恒定，出现/消失不再改变行高。
                .heightIn(min = 32.dp)
                .padding(start = 12.dp, end = 12.dp, top = 4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PlanChip(step = latestPlanStep, onClick = { planSheetOpen = true })
                // 临时对话标记（本会话不记忆）：常驻小字，点一下退出临时对话
                if (ChatStateHolder.currentSessionNoMemory()) {
                    Text(
                        text = stringResource(R.string.chat_temp_chip),
                        color = BrewMuted,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                ChatStateHolder.setSessionNoMemory(ChatStateHolder.currentSessionId, false)
                                Toast.makeText(
                                    ctx,
                                    ctx.getString(R.string.chat_temp_off_toast),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
                contextUsage?.takeIf { it.enabled }?.let { usage ->
                    ContextChip(usage = usage, onClick = { showContextInfo = true })
                }
                // 快捷指令入口（2026-12-17 用户要求）：不用每次手打 "/" —— 点一下把输入框
                // 填成 "/"，slash 菜单即自动展开（onInputChange 包装对恰为 "/" 的输入会
                // 复位 slashDismissed），并拉起键盘。样式与 ContextChip 同族。
                // ⚠️ 图标用 Terminal（命令提示符）而不是 Bolt：Bolt（闪电）已归「主动性」
                // 面板（AI 智能语义），两者同为闪电会让用户分不清（2026-12-17 用户反馈）。
                Icon(
                    imageVector = Icons.Outlined.Terminal,
                    contentDescription = stringResource(R.string.chat_slash_shortcut),
                    tint = BrewMuted,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            hapticTick()
                            input = "/"
                            slashOpenTick++
                            runCatching { inputFocus.requestFocus() }
                        }
                        .padding(horizontal = 6.dp, vertical = 5.dp)
                        .size(16.dp),
                )
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = !pinnedToBottom && messages.isNotEmpty(),
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(150)),
                modifier = Modifier.align(Alignment.Center),
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(BrewPanelHi)
                        .border(1.dp, BrewBorder, RoundedCornerShape(16.dp))
                        .clickable {
                            hapticTick()
                            pinnedToBottom = true
                            scope.launch { stickToBottom(animated = true) }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.chat_scroll_bottom),
                        tint = BrewText,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        // 程序模式条：运行中的本地程序 ↔ 聊天输入框的连接开关
        // 未连接 = 灰条提示"点这里把输入接给程序"；已连接 = 绿条 + 退出按钮
        latestRun?.let { run ->
            val connected = programMode
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // ⚠️ 不能写 `padding(horizontal = …, top = …)` —— 没有这个重载
                    .padding(start = 12.dp, end = 12.dp, top = 8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (connected) BrewSuccess.copy(alpha = 0.12f) else BrewPanel)
                    .border(1.dp, if (connected) BrewSuccess else BrewBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .let { m -> if (connected) m else m.clickable { programMode = true } },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Terminal,
                    contentDescription = null,
                    tint = if (connected) BrewSuccess else BrewChat,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = if (connected) {
                        stringResource(R.string.chat_program_mode_banner, run.label)
                    } else {
                        stringResource(R.string.chat_program_mode_connect, run.label)
                    },
                    color = BrewText,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
                if (connected) {
                    Text(
                        text = stringResource(R.string.chat_program_mode_exit),
                        color = BrewSuccess,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { programMode = false }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }
        }

        // 编辑态横幅：说明"正在编辑哪一条、其后的对话会被清掉"，并给一个退出口。
        // ★ 它替代了原来的独立编辑弹窗 —— 编辑就在下面这个输入框里发生（见 startEdit）。
        editingTarget?.let {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // ⚠️ 不能写 `padding(horizontal = …, top = …)` —— 没有这个重载
                    .padding(start = 12.dp, end = 12.dp, top = 8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(BrewPanel)
                    .border(1.dp, BrewBorder, RoundedCornerShape(10.dp))
                    .padding(start = 10.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Edit,
                    contentDescription = null,
                    tint = BrewChat,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(7.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.chat_msg_edit_title),
                        color = BrewTextBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = stringResource(R.string.chat_msg_edit_hint),
                        color = BrewMuted,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = { cancelEdit() }) {
                    Text(
                        text = stringResource(R.string.chat_common_cancel),
                        color = BrewMuted,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        // 本机网页预览条：容器里有常驻网页服务时显示（点击打开内嵌 WebView 预览）。
        // 数据源是 WebPreviewManager.previews（StateFlow），无服务时整体不渲染。
        WebPreviewBar()

        // 供应商 / 思考深度弹出面板：改为 ModalBottomSheet 上拉层（2026-09-25，与附件菜单同款
        // 交互——点遮罩关闭、从底部滑入），不再以卡片形式插在输入栏上方。两者互斥，同时只开一块。
        if (showProviderPanel) {
            ProviderPickPanel(
                app = app,
                onSwitched = { name, model ->
                    showProviderPanel = false
                    refreshActiveProvider()
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.chat_provider_switched, "$name · $model"),
                        Toast.LENGTH_SHORT,
                    ).show()
                },
                onManage = {
                    showProviderPanel = false
                    settingsOpenProvider = true
                    showSettings = true
                },
                onDismiss = { showProviderPanel = false },
            )
        }
        if (showThinkPanel) {
            ThinkPickPanel(
                current = thinkMode,
                currentCeiling = effortCeiling,
                onSelect = { mode ->
                    setThinkMode(mode)
                    showThinkPanel = false
                },
                onSelectCeiling = { effort -> setEffortCeiling(effort) },
                currentBudgetCap = taskTokenCap,
                onSelectBudget = { cap -> setTaskTokenCap(cap) },
                onDismiss = { showThinkPanel = false },
            )
        }

        // 生成中发送选择弹窗（DSH Go 借鉴 2026-11-22）：排队 / 停止并发送。
        // 走 BrewDialog 规范；橙色 = 等待语义（同定时功能色）。
        if (showBusySendMenu) {
            BrewDialog(
                onDismiss = { showBusySendMenu = false },
                title = stringResource(R.string.chat_busy_send_title),
                iconVector = Icons.Filled.Schedule,
                color = BrewWarning,
            ) {
                BrewDialogContent {
                    Text(
                        text = stringResource(R.string.chat_busy_send_hint),
                        color = BrewMuted,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(14.dp))
                    BrewDialogButton(
                        text = stringResource(R.string.chat_busy_queue),
                        color = BrewWarning,
                        onClick = {
                            // 追加到队尾（可多次入队排多条）；空输入不入队
                            input.trim().takeIf { it.isNotEmpty() }?.let { queuedPrompts.add(it) }
                            input = ""
                            showBusySendMenu = false
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    BrewDialogButton(
                        text = stringResource(R.string.chat_busy_interrupt),
                        color = BrewRed,
                        onClick = {
                            // 与「排队」同口径：中断后队首先发；已排的条目保持队列顺序
                            input.trim().takeIf { it.isNotEmpty() }?.let { queuedPrompts.add(it) }
                            input = ""
                            showBusySendMenu = false
                            // 停止本轮（abort 异步落定后 onResult 触发排队自动发送，
                            // 与「仅停止」共用同一条收尾路径，无竞态）。
                            // 不提前清 sending：进入"正在停止"中间态，等 onResult 落地。
                            stopping = true
                            val sess = try { app.cxrL } catch (e: Exception) { null }
                            if (sess != null) {
                                scope.launch(Dispatchers.IO) { sess.abortCurrentAi() }
                            }
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    // 插话，不打断（2026-11-22 设计评审定稿）：气泡立即上屏（turn=null ——
                    // 轮号由事件流在消费点分配，UI 侧不领号 ⇒ 该气泡不可编辑），
                    // 落盘经 STEP 泳道在轮边界执行，不打断在飞生成。
                    BrewDialogButton(
                        text = stringResource(R.string.chat_busy_interject),
                        color = BrewInfo,
                        onClick = {
                            val text = input.trim()
                            input = ""
                            showBusySendMenu = false
                            if (text.isEmpty()) return@BrewDialogButton
                            appendMsg(true, text)
                            Toast.makeText(
                                ctx,
                                ctx.getString(R.string.chat_interject_sent),
                                Toast.LENGTH_SHORT,
                            ).show()
                            val sess = try { app.cxrL } catch (e: Exception) { null }
                            if (sess != null) sess.interject(text)
                        },
                    )
                }
                BrewDialogActions {
                    BrewDialogButton(
                        text = stringResource(R.string.chat_common_cancel),
                        onClick = { showBusySendMenu = false },
                    )
                }
            }
        }

        // ── 实时执行卡（2026-11-22「过程卡片流」，用户拍板方案）──
        // 生成中常驻输入栏上方：不滚屏就知道正在干什么、等不等你点头、跑了多久、花了多少 token。
        // 头条由 LiveExecCard 从本轮 trace 快照折叠（纯 JVM 判定）；耗时/token 从全局实时态取。
        // BrewInfo 蓝（系统信息族，与"过程"区块同语义）；无进行中步骤（纯闲聊）不显示。
        var genElapsedSec by remember { mutableStateOf(0) }
        LaunchedEffect(sending) {
            if (sending) {
                val start = System.currentTimeMillis()
                while (true) {
                    genElapsedSec = ((System.currentTimeMillis() - start) / 1000L).toInt()
                    delay(1_000)
                }
            } else {
                genElapsedSec = 0
            }
        }
        val liveStepsState by ChatStateHolder.liveSteps.collectAsState()
        val liveTkState by ChatStateHolder.liveTokens.collectAsState()
        val liveHeadline = com.rokidlab.phone.ai.LiveExecCard.headline(liveStepsState)
        val h = liveHeadline
        if (sending && h != null) {
            val headlineText = when (h) {
                is com.rokidlab.phone.ai.LiveExecCard.Headline.Tool ->
                    if (h.awaitingConfirm) stringResource(R.string.chat_live_awaiting)
                    else com.rokidlab.phone.ai.ToolRegistry.displayNameOf(h.toolName, ctx)
                is com.rokidlab.phone.ai.LiveExecCard.Headline.Plan ->
                    stringResource(R.string.chat_live_plan, h.done, h.total)
                is com.rokidlab.phone.ai.LiveExecCard.Headline.Thinking ->
                    stringResource(R.string.chat_live_thinking)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .clip(BrewShapeLarge)
                    .background(BrewInfo.copy(alpha = 0.10f))
                    .border(1.dp, BrewInfo.copy(alpha = 0.45f), BrewShapeLarge)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = headlineText,
                    color = BrewInfo,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = buildString {
                        liveTkState?.let { append(stringResource(R.string.chat_live_tokens, it) + " · ") }
                        append("%d:%02d".format(genElapsedSec / 60, genElapsedSec % 60))
                    },
                    color = BrewInfo.copy(alpha = 0.75f),
                    fontSize = 12.sp,
                )
            }
        }

        // 计划模式横幅（v12）：会话处于只读期时显示；计划落盘后改提示「计划已生成」。
        // 放在输入区上方（与暂停横幅同列），不挤 ChatHeader（369dp 窄屏已满）。
        // 旧任务残留卡（进入计划模式前就存在且未完成）→「继续 / 放弃」，不误报计划就绪。
        PlanModeBanner(
            onApprove = {
                val sid = ChatStateHolder.currentSessionId
                ChatStateHolder.setSessionPlanMode(sid, false)
                hapticTick()
                if (sending) {
                    // 本轮还在只读期里跑（轮首已冻结 planMode）：本轮照旧只读，
                    // 退出位对下一轮生效 —— 不打断在途轮，也不往队列里塞东西。
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.chat_plan_mode_approve_after_turn),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    val prompt = ctx.getString(R.string.chat_plan_mode_approve_prompt)
                    val tb = AgentSessionManager.currentTurn()
                    appendMsg(true, prompt, turn = tb + 1)
                    dispatchAi(prompt, tb)
                }
            },
            onExit = {
                ChatStateHolder.setSessionPlanMode(ChatStateHolder.currentSessionId, false)
                hapticTick()
                Toast.makeText(ctx, ctx.getString(R.string.chat_plan_mode_exited_toast), Toast.LENGTH_SHORT).show()
            },
            // 继续上一任务：退出计划模式（恢复写权限）并把原目标重发 —— 与暂停横幅
            // 「恢复 = 重发原文」同一恢复语义，续做轮会接上残留计划卡的剩余步骤。
            onContinue = { goal ->
                ChatStateHolder.setSessionPlanMode(ChatStateHolder.currentSessionId, false)
                hapticTick()
                if (sending) {
                    Toast.makeText(
                        ctx,
                        ctx.getString(R.string.chat_plan_mode_approve_after_turn),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    val tb = AgentSessionManager.currentTurn()
                    appendMsg(true, goal, turn = tb + 1)
                    dispatchAi(goal, tb)
                }
            },
            onDiscard = {
                AgentTaskStore.clear(ctx.applicationContext, ChatStateHolder.currentSessionId)
                hapticTick()
                Toast.makeText(ctx, ctx.getString(R.string.chat_plan_mode_stale_discarded), Toast.LENGTH_SHORT).show()
            },
        )

        // 暂停横幅（2026-11-22）：上一轮在轮边界被长按停止键挂起 —— 半截正文已落盘，
        // 恢复 = 重发该轮原文（dispatchAi 原路重派）。BrewWarning 橙（需注意但非错误，
        // 与定时/警示同族）。
        pausedResumeText?.let { pr ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .clip(BrewShapeLarge)
                    .background(BrewWarning.copy(alpha = 0.12f))
                    .border(1.dp, BrewWarning.copy(alpha = 0.5f), BrewShapeLarge)
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.chat_paused_banner),
                    color = BrewWarning,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    pausedResumeText = null
                    if (pr.isNotBlank() && !sending) {
                        val tb = AgentSessionManager.currentTurn()
                        appendMsg(true, pr, turn = tb + 1)
                        dispatchAi(pr, tb)
                    }
                }) {
                    Text(
                        text = stringResource(R.string.chat_paused_resume),
                        color = BrewWarning,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // 引用条（把某条历史消息挂到下一轮当上下文）
        quoted?.let { q ->
            PendingAttachBar(
                fileName = null,
                fileTruncated = false,
                imageThumb = null,
                imageName = null,
                quoteText = q.content,
                quoteFromUser = q.isUser,
                onRemoveFile = {},
                onRemoveImage = {},
                onRemoveQuote = { quoted = null },
            )
        }

        // 排队条（DSH Go 借鉴 2026-11-22）：生成中排队的消息，本轮回复结束自动发出；
        // 多条排队逐条一行，✕ 单独撤回该条（其余条目与队列顺序不动）
        queuedPrompts.forEach { qp ->
            QueuedPromptBar(text = qp, onCancel = { queuedPrompts.remove(qp) })
        }

        // 待发送附件提示条（选了文件/图片但还没发）
        if (pendingFile != null || pendingImageThumb != null) {
            // 上下文占比：文件正文字数 / 当前模型的上下文窗口（同一份能力结论驱动压缩阈值，
            // 这里只是把它提前显示给用户 —— 免得"发完才发现被截断"）
            val ctxWindow = com.rokidlab.phone.ai.llm.LlmRegistry
                .capabilities(
                    try { app.cxrL.getAiConfig() } catch (e: Exception) {
                        com.rokidlab.phone.domain.AiConfig()
                    },
                    ctx,
                )
                .contextWindow
            PendingAttachBar(
                fileName = pendingFile?.name,
                fileTruncated = pendingFile?.truncated == true,
                fileChars = pendingFile?.text?.length,
                contextWindow = ctxWindow,
                imageThumb = pendingImageThumb,
                imageName = pendingImage?.let { ctx.getString(R.string.chat_attach_image) },
                quoteText = null,
                quoteFromUser = false,
                onRemoveFile = { pendingFile = null },
                onRemoveImage = {
                    pendingImage = null
                    pendingImageThumb = null
                },
                onRemoveQuote = {},
            )
        }

        // 底部输入区：上层 = 文字输入；下层 = 工具行（供应商 / 思考 / 拍照 / 知识库 / 附件 / 发送）
        //
        // ⚠️ 尺寸必须**对齐 UI-DESIGN.md §1.4 的全局规范**，别再自己拍数字：
        //    · 页面水平 padding **16dp**（原先输入区 14 / 消息列表 14 / 顶栏 16 三套并存 ⇒ 已统一）
        //    · 圆角走刻度 `BrewShapeLarge(16dp)`、按钮 `BrewShapeStandard(12dp)`（别硬编码数字，
        //      刻度一改全站跟着走；上一版手写的 39dp 是刻度外的野值）
        //    · 边框**全站统一 1dp**（1.5x 那版写了 1.5dp，违反规范）
        //    · 内边距 16dp
        // ⚠️ 2026-09-24 两轮才收敛的教训：字号 + 圆角 + 按钮尺寸**别同时放大**，
        //    22sp + 39dp + 45/57dp 叠起来就是"膨胀的胶囊"（用户原话"又大了"）。
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp)
                // 顺序很重要：clip 必须在 background/border **之前**。
                // 旧顺序先画了方形背景再 clip，背景不被裁剪 → 圆角外露出灰色方角。
                .clip(BrewShapeLarge)
                .background(BrewPanel)
                .border(1.dp, BrewBorder, BrewShapeLarge)
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        ) {
            // 上层：文字输入占满整行（ChatInputField 已拆出——ChatModule ART 体积红线，见其 KDoc）
            ChatInputField(
                input = input,
                onInputChange = { input = it },
                onSend = { send() },
                onClearRequest = { showClearConfirm = true },
                onHaptic = { hapticTick() },
                inputFocus = inputFocus,
                programMode = programMode,
                programLabel = latestRun?.label,
                // 快捷指令图标（chip 行）打开菜单用的打点：父级直接把 input 填成 "/"
                // 不经过 TextField.onValueChange，slashDismissed 不会自己复位 —— 靠它推开菜单
                slashOpenTick = slashOpenTick,
            )
            ChatInputDockSeat() // B2：输入区 dock seat——空座=原 Spacer(8.dp)，见 DshSeatHost
            // 下层工具行：左＝供应商图标（已配置则画该品牌图标，未配置默认云图标）+ 思考深度（默认自动）
            // + 原顶部标题栏的四个功能图标（本机模式 / 拍照 / 知识库 / 清空，风格与左边两个统一）；
            // 右＝附件（上拉菜单：文件 / 图片）+ 发送/停止（纯图标圆钮）
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 供应商图标：已配置在线槽位（有密钥）时显示品牌图标，否则默认云图标。
                // 有官方全彩 logo（如 WorkBuddy 猫头）优先用 logo（不 tint，原色才是品牌色）
                val providerLogo = activeProviderId?.let { ProviderIcons.logoOf(it) } ?: 0
                val providerRes = activeProviderId?.let { ProviderIcons.resOf(it) } ?: 0
                val providerAccent =
                    activeProviderId?.let { providerAccentOf(it) } ?: BrewMuted
                ToolBarIcon(
                    selected = showProviderPanel,
                    accent = providerAccent,
                    description = stringResource(R.string.chat_provider_pick_title),
                    onClick = {
                        showProviderPanel = !showProviderPanel
                        showThinkPanel = false
                    },
                    modifier = Modifier.revealable(
                        TourKey.CHAT_PROVIDER, revealState, RevealShape.RoundRect(10.dp), PaddingValues(2.dp),
                    ),
                ) {
                    if (providerLogo != 0) {
                        Image(
                            painter = painterResource(providerLogo),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    } else if (providerRes != 0) {
                        Icon(
                            painter = painterResource(providerRes),
                            contentDescription = null,
                            tint = providerAccent,
                            modifier = Modifier.size(18.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Cloud,
                            contentDescription = null,
                            tint = if (showProviderPanel) providerAccent else BrewMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                // 思考深度：图标色与拍照/知识库统一（BrewChat，2026-09-25 用户要求"跟左侧另外三个同色"），
                // 选中态只靠背景高亮表达，不再用琥珀色单独立异
                ToolBarIcon(
                    selected = thinkMode == "deep",
                    accent = BrewChat,
                    description = stringResource(R.string.chat_think_mode_title),
                    onClick = {
                        showThinkPanel = !showThinkPanel
                        showProviderPanel = false
                    },
                    modifier = Modifier.revealable(
                        TourKey.CHAT_THINK, revealState, RevealShape.RoundRect(10.dp), PaddingValues(2.dp),
                    ),
                ) {
                    Icon(
                        imageVector = when (thinkMode) {
                            "deep" -> Icons.Filled.Psychology
                            "off" -> Icons.Filled.PsychologyAlt
                            else -> Icons.Outlined.Psychology
                        },
                        contentDescription = null,
                        tint = BrewChat,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                // 拍照 / 知识库留在输入栏（发消息前的取材动作）；本机模式与清空已挪回顶栏
                ToolBarIcon(
                    selected = false,
                    accent = BrewChat,
                    description = stringResource(R.string.chat_photo_ask),
                    onClick = { askPhotoAi() },
                    modifier = Modifier.revealable(
                        TourKey.CHAT_PHOTO, revealState, RevealShape.RoundRect(10.dp), PaddingValues(2.dp),
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Filled.PhotoCamera,
                        contentDescription = null,
                        tint = BrewChat,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                ToolBarIcon(
                    selected = false,
                    accent = BrewChat,
                    description = stringResource(R.string.chat_kb),
                    onClick = { showKbDialog = true },
                    modifier = Modifier.revealable(
                        TourKey.CHAT_KB, revealState, RevealShape.RoundRect(10.dp), PaddingValues(2.dp),
                    ),
                ) {
                    // 书本图标（2026-09-28 用户要求）：与 Agent 过程里「知识库」步骤同款（MenuBook），
                    // 语义直读"读书/文档"，比文件夹更贴知识库
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                        contentDescription = null,
                        tint = BrewChat,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                // 主动性面板：陪伴场景 + 闲聊频率 + 主动功能开关（早晚安/简报/关怀/回访/闲聊/走走拍拍）
                // 图标即状态：勿扰场景时按钮不点亮、Bolt 转灰，避免「以为开着其实全关」
                // （非 snapshot state，靠 showProactivePanel 等状态变化触发重算，够用）
                val proactiveOff = com.rokidlab.phone.proactive.ProactiveGate.get(ctx).isMuted()
                ToolBarIcon(
                    selected = !proactiveOff,
                    accent = BrewChat,
                    description = stringResource(R.string.chat_proactive_title),
                    onClick = { showProactivePanel = true },
                    modifier = Modifier.revealable(
                        TourKey.CHAT_PROACTIVE, revealState, RevealShape.RoundRect(10.dp), PaddingValues(2.dp),
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Bolt,
                        contentDescription = null,
                        tint = if (proactiveOff) BrewMuted else BrewChat,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                // 附件键：与发送键**同尺寸同形状**（都是圆形 38dp）——
                // 它俩是同一类动作（对"这条消息"的操作），尺寸一致才读成一个组；
                // 左侧 4 个工具钮是方形小圆角（另一组：设置类动作）。用户明确要求"大小一致"。
                // 激活色 = BrewRed（2026-09-25 用户要求与发送键"停止"态同色）：红色在本栏的
                // 语义被统一为"这条消息的进行时/待决动作"，紫色退场后全栏只剩 3 个功能色
                ToolBarCircleButton(
                    selected = showAttachSheet,
                    accent = BrewRed,
                    description = stringResource(R.string.chat_attach_title),
                    enabled = !sending && !readingAttach,
                    onClick = { showAttachSheet = true },
                    modifier = Modifier.revealable(
                        TourKey.CHAT_ATTACH, revealState, RevealShape.Circle, PaddingValues(2.dp),
                    ),
                ) {
                    if (readingAttach) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = BrewRed,
                        )
                    } else {
                        // 图标用「加号」而不是回形针：这一排按钮读的是"下一步动作"，
                        // ＋ 的语义（添加素材）比回形针（表示"这是个附件"）更直接
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            tint = if (showAttachSheet) BrewRed else BrewMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                // 发送 / 停止：右下角圆形图标钮（**与附件键同尺寸 38dp**，只图标无文字）
                // 第三态「查找手机响铃中」（2026-10-15 新增）：发送键临时变「停止响铃」，
                // 本次点击**不发消息** —— 用户要求（说「查找手机」后走到手机旁按发送键停铃）。
                val finding = PhoneFinder.ringing.value
                val canSend = sending || finding || input.isNotBlank() || pendingFile != null || pendingImage != null
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .revealable(
                            TourKey.CHAT_SEND, revealState, RevealShape.Circle, PaddingValues(2.dp),
                        )
                        .clip(RoundedCornerShape(19.dp))
                        .background(
                            when {
                                sending -> BrewRed
                                finding -> BrewRed
                                // 程序模式：绿色 = 输入直发程序（不进 AI）；与未连接时的 BrewChat 区分
                                canSend && programMode && latestRun != null -> BrewSuccess
                                canSend -> BrewChat
                                else -> BrewPanelHi
                            }
                        )
                        // 点按语义不变（停止/发送）；**长按 = 暂停**（2026-11-22）：生成中长按
                        // 停止键请求在轮边界温和挂起（不打断在飞轮、保留半截正文），挂起后
                        // 输入栏上方出「已暂停」横幅。点按停止的"当场作废"语义保持不变。
                        .combinedClickable(
                            enabled = canSend,
                            onLongClick = if (sending) {
                                {
                                    hapticTick()
                                    val sess = try { app.cxrL } catch (e: Exception) { null }
                                    sess?.requestAiPause()
                                }
                            } else null,
                        ) {
                            hapticTick()
                            if (sending) {
                                if (input.isNotBlank()) {
                                    // DSH Go 插话体系借鉴（2026-11-22）：生成中输入框有字点发送
                                    // = 弹「排队 / 停止并发送」选择（点按意图明显是想发这条消息）；
                                    // 空输入点按 = 仅停止（原行为不变）。
                                    showBusySendMenu = true
                                } else {
                                    // 停止当前回复：取消模型生成 + 停眼镜端播报（abortCurrentAi 内含
                                    // tts_stop 下行，放后台线程避免阻塞主线程）。
                                    // 保持 sending=true 并进入 stopping：abort 只是请求取消，
                                    // 在途工具可能还要跑完，等 onResult 才允许说"已停止"。
                                    stopping = true
                                    val sess = try { app.cxrL } catch (e: Exception) { null }
                                    if (sess != null) {
                                        scope.launch(Dispatchers.IO) {
                                            sess.abortCurrentAi()
                                        }
                                        // 兜底：onResult 理应覆盖每条出口；万一漏一条，
                                        // 不能让用户永远卡在"正在停止"（比假停止更糟）。
                                        scope.launch {
                                            delay(3_000)
                                            if (stopping) {
                                                Log.w(TAG, "stop did not settle in 3s, force reset")
                                                stopping = false
                                                sending = false
                                            }
                                        }
                                    }
                                }
                            } else if (finding) {
                                // 响铃期间发送键 = 停止响铃（不发消息）；PhoneFinder.stop 幂等
                                PhoneFinder.stop()
                                Toast.makeText(ctx, R.string.chat_find_phone_stopped, Toast.LENGTH_SHORT).show()
                            } else {
                                send()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val active = canSend
                    if (stopping) {
                        // 取消请求已发出、终端尚未落地：显示"正在停止"，不谎报已停
                        androidx.compose.material3.CircularProgressIndicator(
                            color = BrewBg,
                            strokeWidth = 2.dp,
                            modifier = Modifier
                                .size(18.dp)
                                .semantics {
                                    contentDescription = ctx.getString(R.string.chat_stopping)
                                },
                        )
                    } else if (sending) {
                        Icon(
                            imageVector = Icons.Filled.Clear,
                            contentDescription = stringResource(R.string.chat_stop),
                            tint = BrewBg,
                            modifier = Modifier.size(18.dp),
                        )
                    } else if (finding) {
                        // 铃铛图标直读「正在响、点了就停」；description 沿用「停止」文案
                        Icon(
                            imageVector = Icons.Filled.NotificationsActive,
                            contentDescription = stringResource(R.string.chat_stop),
                            tint = BrewBg,
                            modifier = Modifier.size(18.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = stringResource(R.string.chat_send),
                            tint = if (active) BrewBg else BrewMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }

    // 左缘热区：从屏幕最左侧向右滑超过阈值 → 唤起快捷面板（独立小 Composable，
    // 避免 ChatModule 方法体继续膨胀触发 ART VerifyError——2026-11-21 装机踩过）
    // 全页右滑手势已挂在消息区容器上（见上方两处 pointerInput），边缘热区不再需要

    }

    // 上拉菜单：发送给大模型（文件 / 图片 / 拍照，可选重发上次附件）
    if (showAttachSheet) {
        ChatAttachSheet(
            // 选择器只放行**能识别的格式**（与读取侧白名单同源，见 ChatAttachments.pickerMimes）：
            // 放行再拒绝会让用户觉得"能选却发不出去"，比一开始看不到更困惑
            onPickFile = {
                showAttachSheet = false
                runCatching { filePicker.launch(ChatAttachments.pickerMimes) }
            },
            onPickImage = {
                showAttachSheet = false
                runCatching { imagePicker.launch(ChatAttachments.pickerImageMimes) }
            },
            onTakePhoto = {
                showAttachSheet = false
                launchCamera()
            },
            onRetryLast = if (lastFile != null || lastImage != null) {
                {
                    showAttachSheet = false
                    pendingFile = lastFile
                    pendingImage = lastImage
                    // ★ 审计修 2026-10-26：lastImage 是可变状态，异步协程里 !! 可能踩空
                    //   （判空后、IO 读图前被别的路径置 null ⇒ NPE）。改 let 捕获快照。
                    lastImage?.let { img ->
                        scope.launch {
                            pendingImageThumb = withContext(Dispatchers.IO) {
                                runCatching {
                                    // 同 cameraLauncher/picker：缩略图采样解码（M12），防大图 OOM
                                    decodeSampledBitmap(
                                        java.io.File(img.fileUrl.removePrefix("file://")),
                                        CHAT_THUMB_MAX_PX,
                                    )
                                }.getOrNull()
                            }
                        }
                    }
                }
            } else {
                null
            },
            onDismiss = { showAttachSheet = false },
        )
    }

    if (showSettings) {
        ChatSettingsDialog(
            app = app,
            onDismiss = {
                showSettings = false
                // 下次从齿轮进入时回到设置页首页
                settingsOpenProvider = false
                settingsOpenPluginCenter = false
            },
            openProviderPage = settingsOpenProvider,
            openPluginCenter = settingsOpenPluginCenter,
        )
    }

    // 快捷面板（侧边栏）：桌宠点击唤起。技能行点击 = 把使用指引填进输入框（与「/」菜单同款
    // 语义，模型按技能名调 load_skill）；底部入口直达插件中心（2026-11-24）。
    // 历史页（2026-11-22 升级）：全部分组会话目录，直传 ChatStateHolder 可观察列表，
    // 点会话切换（此前只列当前会话内轮次，新建对话后旧对话看不到——用户反馈）。
    val sessionsForPanel = ChatStateHolder.sessions
    val groupsForPanel = ChatStateHolder.groups

    // 插件宠物覆盖层（2026-11-22）：开关开启且侧栏 store 有可运行插件时，
    // 全屏透明 WebView 跑插件自绘宠物（点击/拖拽/AI 反应全是插件自带），
    // 同时隐藏原生 ChatPet（一个屏幕一只宠物）。放在 ChatSidePanel 之前 = 侧栏盖住它。
    // C-M4：labBusy 直写改经 DshEventPush.setBusy——语义不变，上升沿补发 turn/start。
    // 阶段 B（2026-11-24）：原行原地改写挂上状态适配器（ensureInit + 发轮沿广告
    // lab/contextWindow），ChatModule 零净增行——逻辑全在 DshStatusPush。
    LaunchedEffect(sending) { DshStatusPush.onSendingEdge(sending, app, ctx); DshEventPush.setBusy(sending) }
    // 进聊天页先无条件恢复持久化状态（prefs 开关 + 侧栏插件勾选）——之前 sync 藏在
    // DshPetOverlay 里、而它只在 liveEnabled=true 时才组合，重启后永远读不回开关（死锁）。
    LaunchedEffect(Unit) {
        DshPetOverlayState.sync(ctx)
        DshPetOverlayState.refreshSidePanel(ctx)
    }
    // 聊天背景壁纸：进页恢复激活壁纸（prefs → snapshot state，壁纸层据此重组）
    LaunchedEffect(Unit) { WallpaperStore.loadActive(ctx) }
    // 主题开机动画（2026-11-24 完整复刻 DSH cinema 剧本）：整块抽到 ThemeBootHost
    // （ChatScreenKt.ChatModule 已顶到 ART 校验器的方法体上限，VerifyError 教训——
    //  ChatModule 里一行都别多放，新增逻辑一律开独立 Composable/文件）
    ThemeBootHost()
    if (DshPetOverlayState.liveEnabled) {
        DshPetOverlay(Modifier.fillMaxSize())
    }

    ChatSidePanel(
        visible = showSidePanel,
        onDismiss = { showSidePanel = false },
        onUseSkill = { name ->
            input = ctx.getString(R.string.chat_slash_skill_insert, name)
        },
        onOpenPluginCenter = {
            // 直达插件中心（2026-11-24）：不再套壳设置页
            settingsOpenPluginCenter = true
            showSettings = true
        },
        sessions = sessionsForPanel,
        groups = groupsForPanel,
        currentSessionId = ChatStateHolder.currentSessionId,
        currentSessionTitle = sessionsForPanel
            .firstOrNull { it.id == ChatStateHolder.currentSessionId }?.title.orEmpty(),
        onSwitchSession = { id ->
            ChatStateHolder.switchTo(id)
        },
    )

    if (showClearConfirm) {
        ConfirmClearChatDialog(
            onConfirm = {
                // ★ 审计修 2026-10-26：clear() 现返回是否真清空；被生成门禁拦下时
                //   不得连带清会话记忆（否则绕过 H1 竞态保护），并给用户可见提示
                // ★ 2026-12-17：清空对话的统一收口已下沉到 ChatStateHolder.clear() ——
                //   消息 + AI 上下文记忆 + 该会话任务检查点 + 计划模式一并清，不再由 UI 补刀。
                if (!ChatStateHolder.clear()) {
                    Toast.makeText(ctx, ctx.getString(R.string.chat_clear_blocked_generating), Toast.LENGTH_SHORT).show()
                }
                showClearConfirm = false
            },
            onDismiss = { showClearConfirm = false },
        )
    }

    if (showKbDialog) {
        KbManageDialog(onDismiss = { showKbDialog = false })
    }
    if (showProactivePanel) {
        ProactivePanel(onDismiss = { showProactivePanel = false })
    }

    if (showSessions) {
        ChatSessionsDialog(
            onDismiss = { showSessions = false },
            onOpenRecords = { recordsTarget = it },
            onEditPrompt = { promptTarget = it },
            // 生成/答题进行中置灰会话结构操作（2026-10-17 审计修）：
            // ChatStateHolder 侧的 blockedByGenerating 是权威闸门，这里补 UI 反馈
            busy = sending || ChatStateHolder.isGenerating(),
        )
    }

    // 对话记录图（节点连接图 + 搜索 + 导出 + 逐条复制/编辑/删除）。
    // 由本页 host 而不是由会话列表 host：里面的「编辑重发」要落到**下面的输入框**上，
    // 那是本 Composable 的状态（`startEdit`）；会话列表拿不到它。
    recordsTarget?.let { target ->
        SessionRecordsDialog(
            meta = target,
            isCurrent = target.id == ChatStateHolder.currentSessionId,
            onCopy = { copyText(it) },
            onEditMessage = { msg ->
                // 关掉两层弹层，让用户直接看到输入框里预填好的那条
                recordsTarget = null
                showSessions = false
                startEdit(msg)
            },
            onDeleteMessage = { msg ->
                ChatStateHolder.deleteMessage(msg.id)
                contextRefresh++
            },
            onDismiss = { recordsTarget = null },
        )
    }

    // 本会话提示词（见 ChatSessionMeta.systemPrompt）
    promptTarget?.let { target ->
        SessionPromptDialog(
            initial = ChatStateHolder.sessionPrompt(target.id),
            onConfirm = { text ->
                ChatStateHolder.setSessionPrompt(target.id, text)
                promptTarget = null
            },
            onDismiss = { promptTarget = null },
        )
    }

    // 消息级操作：引用 / 复制 / 编辑重发 / 重新生成 / 删除
    actionTarget?.let { target ->
        // ⚠️ 这里保持**零净增**：反馈的最新快照与写入都已收口到 ChatMessageActionsDialog
        //    （见其 onFeedback 默认参数）。ChatModule 已顶到 ART 校验器方法体上限，
        //    而 let{} 是 inline，任何新增局部变量/Lambda 都会内联进主方法体 →
        //    registers 继续上涨 → VerifyError（2026-11-21 / 11-29 两次真机踩过）。
        ChatMessageActionsDialog(
            msg = target,
            canRegenerate = canRewind(target),
            onQuote = {
                // 引用 = 把这条原文挂到下一轮上下文里。比"复制 → 粘到输入框"少一步，
                // 而且不会把原文混进用户自己写的问题里（模型能分清"引用的材料"与"我的指令"）。
                quoted = target
                actionTarget = null
            },
            onCopy = {
                copyText(target.content)
                actionTarget = null
            },
            onEdit = {
                startEdit(target)
                actionTarget = null
            },
            onRegenerate = {
                regenerate(target)
                actionTarget = null
            },
            onDelete = {
                ChatStateHolder.deleteMessage(target.id)
                actionTarget = null
            },
            onDismiss = { actionTarget = null },
        )
    }

    if (showContextInfo) {
        contextUsage?.let { usage ->
            ContextUsageSheet(
                usage = usage,
                onCompact = {
                    val r = runCatching { AgentSessionManager.compactNow() }.getOrNull()
                    contextRefresh++
                    r != null
                },
                onNewSession = {
                    ChatStateHolder.newSession()
                    showContextInfo = false
                },
                onOpenTrace = { showTrace = true },
                onDismiss = { showContextInfo = false },
            )
        }
    }

    if (showTrace) {
        SessionTraceDialog(
            onDismiss = { showTrace = false },
            // 4c-3 远程驱动（POST /run）：text 走与手打完全同一条发送路径（气泡 + dispatchAi
            // + 事件流）。忙时拒绝（返回 false → 服务端回 409，远程方自己决定重试）；
            // UI 侧的排队条语义是交互专属，不给远程通道套用。
            onRemoteRun = { text ->
                val t = text.trim()
                if (t.isEmpty() || sending || ChatStateHolder.isGenerating()) {
                    false
                } else {
                    // 轮号与 send() 同口径：加气泡之前取号（beginTurn 在服务层异步执行）
                    val turnBefore = AgentSessionManager.currentTurn()
                    // 气泡与派发切主线程：viewer 连接线程直接写 UI 状态会绕过 Compose 快照语义
                    scope.launch(Dispatchers.Main.immediate) {
                        appendMsg(true, t, turn = turnBefore + 1)
                        dispatchAi(t, turnBefore)
                    }
                    true
                }
            },
        )
    }

    // 任务计划浮层：内容**实时**取最新那条计划（生成中步骤状态会就地更新，不需要重开）；
    // 还没有计划（latestPlanStep == null）也要能打开 —— 给一句"当前没有任务计划"（入口恒常可见）
    if (planSheetOpen) {
        PlanSheet(step = latestPlanStep, onDismiss = { planSheetOpen = false })
    }

    // 首次进入乐奇的通知权限说明框
    if (showNotifPermDialog) {
        BrewDialog(
            onDismiss = {
                showNotifPermDialog = false
                prefs.edit().putBoolean(KEY_NOTIF_PERM_PROMPTED, true).apply()
            },
            title = stringResource(R.string.notif_perm_title),
            iconVector = Icons.Filled.Notifications,
            color = BrewInfo,
        ) {
            BrewDialogContent {
                Text(stringResource(R.string.notif_perm_message), color = BrewMuted, fontSize = 14.sp)
            }
            BrewDialogActions {
                BrewDialogButton(
                    text = stringResource(R.string.notif_perm_later),
                    onClick = {
                        showNotifPermDialog = false
                        prefs.edit().putBoolean(KEY_NOTIF_PERM_PROMPTED, true).apply()
                    },
                    color = BrewMuted,
                )
                Spacer(Modifier.width(8.dp))
                BrewDialogButton(
                    text = stringResource(
                        if (notifPermNeedSettings) R.string.notif_perm_open_settings
                        else R.string.notif_perm_enable
                    ),
                    onClick = {
                        if (notifPermNeedSettings) {
                            openAppNotificationSettings()
                            showNotifPermDialog = false
                            prefs.edit().putBoolean(KEY_NOTIF_PERM_PROMPTED, true).apply()
                        } else {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    color = BrewInfo,
                )
            }
        }
    }
}

/**
 * 新消息入场：淡入 + 轻微上移，**一次性**。
 *
 * [fresh] = 这条是不是刚新增的那条（[ChatModule] 里的 appearId 判定）。
 * 用 rememberSaveable 记「动画放过了没有」：LazyColumn 滚动回收后重新进入组合不再重放，
 * 也不会因为流式更新（同一条消息高频重组）把动画掐断重来。
 */
@Composable
private fun BubbleAppear(fresh: Boolean, content: @Composable () -> Unit) {
    var pending by rememberSaveable { mutableStateOf(fresh) }
    val progress = remember { Animatable(if (pending) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (pending) {
            progress.animateTo(1f, tween(durationMillis = 240, easing = FastOutSlowInEasing))
            pending = false
        }
    }
    Box(
        modifier = Modifier.graphicsLayer {
            alpha = progress.value
            translationY = (1f - progress.value) * 20f
        },
    ) {
        content()
    }
}

/**
 * 欢迎页建议词 chip：点击直接发送，**长按进入自定义**（编辑框见欢迎页调用处）。
 * combinedClickable 需要 ExperimentalFoundationApi，收敛在这个小组件里避免传染整个文件。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WelcomeSuggestion(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Text(
        text = text,
        color = BrewText,
        fontSize = 13.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(BrewPanel)
            .border(1.dp, BrewBorder, RoundedCornerShape(18.dp))
            .combinedClickable(
                enabled = enabled,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

/**
 * 计划模式横幅（v12）：只读调研期的常驻提示 + 出口按钮。
 *
 * - 可见性直接读 [ChatStateHolder.currentSessionPlanMode]（会话索引是 SnapshotStateList，
 *   模式位一变即重组）；
 * - **三态**（2026-12-17，按任务卡状态区分，不再"进入就清卡"）：
 *   1. `ready`  — 本模式内 `update_plan` 新落盘的计划（任务卡 updatedAt ≥ 进入时刻）⇒
 *      「计划已生成」+ 批准执行 / 退出；
 *   2. `stale`  — 进入计划模式**之前**就存在的未完成任务卡（updatedAt < 进入时刻）⇒
 *      「上次任务未完成」+ 继续（退出计划模式并重发原目标）/ 放弃（清卡）。
 *      没有这个区分，刚切模式一句话没说就会误显「计划已生成」（读到的其实是上一任务的卡）；
 *   3. `else`   — 调研中普通横幅 + 退出。
 * - 文件读不进组合期每帧做：`remember` 以消息条数 + 最后一条 trace 条数为键，
 *   新一轮回复落地才重算（够用且不会在主线程反复读盘）。
 */
@Composable
private fun PlanModeBanner(
    onApprove: () -> Unit,
    onExit: () -> Unit,
    onContinue: (String) -> Unit,
    onDiscard: () -> Unit,
) {
    val ctx = LocalContext.current
    val inPlan = ChatStateHolder.currentSessionPlanMode()
    if (!inPlan) return
    val since = ChatStateHolder.currentSessionPlanModeSince()
    val msgCount = ChatStateHolder.messages.size
    val lastTraceSize = ChatStateHolder.messages.lastOrNull()?.trace?.size ?: 0
    // 本地「放弃」打点：放弃后消息数不变，需要本地键立即回到普通横幅
    var staleCleared by remember { mutableStateOf(false) }
    val card = remember(inPlan, msgCount, lastTraceSize, staleCleared) {
        if (staleCleared) {
            null
        } else {
            runCatching { AgentTaskStore.readCard(ctx.applicationContext, ChatStateHolder.currentSessionId) }.getOrNull()
        }
    }
    val planReady = card != null && card.steps.isNotEmpty() && since > 0 && card.updatedAt >= since
    val staleTask = !planReady && card != null && card.steps.isNotEmpty() && since > 0
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(BrewShapeLarge)
            .background(BrewInfo.copy(alpha = 0.12f))
            .border(1.dp, BrewInfo.copy(alpha = 0.5f), BrewShapeLarge)
            .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when {
                planReady -> stringResource(R.string.chat_plan_mode_ready)
                staleTask -> stringResource(
                    R.string.chat_plan_mode_stale_banner,
                    card.goal.take(24),
                )
                else -> stringResource(R.string.chat_plan_mode_banner)
            },
            color = BrewInfo,
            fontSize = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (planReady) {
            // 计划还没出来时不显示「批准执行」（没有可批准的计划，点了只会让模型困惑）；
            // 计划落盘后才出现，与文案「计划已生成 · 点「批准执行」开始动手」一致。
            TextButton(onClick = onApprove) {
                Text(
                    text = stringResource(R.string.chat_plan_mode_approve),
                    color = BrewInfo,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (staleTask) {
            TextButton(onClick = { onContinue(card.goal) }) {
                Text(
                    text = stringResource(R.string.chat_plan_mode_stale_continue),
                    color = BrewInfo,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            TextButton(onClick = {
                staleCleared = true
                onDiscard()
            }) {
                Text(
                    text = stringResource(R.string.chat_plan_mode_stale_discard),
                    color = BrewMuted,
                )
            }
        }
        if (!staleTask) {
            TextButton(onClick = onExit) {
                Text(
                    text = stringResource(R.string.chat_plan_mode_exit),
                    color = BrewMuted,
                )
            }
        }
    }
}

/**
 * 底部输入框 + @知识库 / /指令 两个下拉菜单（2026-11-21 自 ChatModule 拆出）。
 * ChatModule 方法体在 ART 校验器寄存器上限边缘（copy-cat1 VerifyError，装机实测），
 * 输入区整段（BasicTextField + 两菜单 ≈240 行）必须独立成 Composable。
 * at/slash 的四个局部状态只被输入区消费，随块一起迁出，ChatModule 不再感知。
 */
@Composable
private fun ChatInputField(
    input: String,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onClearRequest: () -> Unit,
    onHaptic: () -> Unit,
    inputFocus: FocusRequester,
    programMode: Boolean,
    programLabel: String?,
    /** >0 且递增 = 快捷指令图标请求展开 slash 菜单（复位手动关闭态；见调用处注释） */
    slashOpenTick: Int = 0,
) {
    val ctx = LocalContext.current
    var atDismissed by remember { mutableStateOf(false) }
    var kbDocs by remember { mutableStateOf<List<KbDocInfo>>(emptyList()) }
    LaunchedEffect(input.endsWith("@")) {
        if (input.endsWith("@")) {
            val docs = withContext(Dispatchers.IO) {
                runCatching { KnowledgeBase.listDocs(ctx) }.getOrDefault(emptyList())
            }
            kbDocs = docs
            // 空库也必须给反馈：菜单弹出条件要求 kbDocs 非空，静默不弹就是「输入 @ 没反应」
            if (docs.isEmpty()) {
                Toast.makeText(ctx, ctx.getString(R.string.chat_at_kb_empty), Toast.LENGTH_SHORT).show()
            }
        }
    }
    // 「/」快捷菜单：输入以「/」开头（且还没打完第一个词）时浮出「内置指令 + 已装技能」。
    // 与 @ 同款模式：菜单可见性只认输入形状；技能点击插入自然语言指引（模型按技能名
    // 调 load_skill —— 系统提示里已注入技能清单），内置指令点击直接执行。
    // ⚠️ 与 @ 菜单互斥：输入同时以 / 开头又以 @ 结尾（"/foo@"）时只显示 / 菜单
    //    （两个 popup 同时展开会重叠，见下方 @ 菜单的 expanded 条件）。
    var slashDismissed by remember { mutableStateOf(false) }
    // 快捷指令图标打开菜单：父级填 "/" 不走 onValueChange，这里补复位（tick 递增即请求展开）
    LaunchedEffect(slashOpenTick) {
        if (slashOpenTick > 0) slashDismissed = false
    }
    // C3（第十一批）：popupSelect 的待选项（非空 = 弹选择器）。值是「命令 + 插件给的选项」。
    var pluginCmdOptions by remember {
        mutableStateOf<Pair<DshCommandLedger.Command, List<DshCommandDispatch.CommandOption>>?>(null)
    }
    /** 执行回调：处理数 0 = 插件没接手 ⇒ 填进输入框并说明（不假装已执行）。 */
    fun afterRun(cmd: DshCommandLedger.Command, handled: Int) {
        if (handled == 0) {
            onInputChange("/${cmd.name}")
            Toast.makeText(
                ctx,
                ctx.getString(R.string.chat_slash_plugin_cmd_decl_only, cmd.name),
                Toast.LENGTH_SHORT,
            ).show()
        }
        slashDismissed = false
    }
    var slashSkills by remember { mutableStateOf<List<SkillRegistry.SkillMeta>>(emptyList()) }
    // 「/」菜单工作流快捷方式（2026-12-18 用户纠正：放在输入 "/" 弹出的菜单，不是侧边栏）：
    // 已沉淀的工作流模板清单，点一项 = 把「请按工作流「X」执行：」填进输入框
    var slashWorkflows by remember { mutableStateOf<List<WorkflowTemplateStore.Template>>(emptyList()) }
    val slashActive = input.startsWith("/") && !input.contains(" ") && !input.contains("\n")
    LaunchedEffect(slashActive) {
        if (slashActive) {
            slashSkills = withContext(Dispatchers.IO) {
                runCatching {
                    // 技能总开关关掉时 load_skill 工具根本不下发，菜单列了也白列
                    if (SkillRegistry.isEnabled(ctx)) {
                        SkillRegistry.listSkills(ctx).filter { it.enabled }
                    } else {
                        emptyList()
                    }
                }.getOrDefault(emptyList())
            }
            slashWorkflows = withContext(Dispatchers.IO) {
                runCatching { WorkflowTemplateStore.list(ctx) }.getOrDefault(emptyList())
            }
        }
    }
    Box(modifier = Modifier.fillMaxWidth()) {
        BasicTextField(
            value = input,
            onValueChange = {
                onInputChange(it)
                // 手动删掉 @ 后允许再次触发（点菜单外关闭则不再自动弹出，直到 @ 重新输入）
                if (!it.endsWith("@")) atDismissed = false
                // 「/」菜单同理；额外放行「删回裸 /」—— 否则点过菜单外关闭后，
                // 把 "/ab" 删成 "/" 不会重置 dismissed，菜单像坏掉一样不再弹
                val slashActiveNow = it.startsWith("/") && !it.contains(" ") && !it.contains("\n")
                if (!slashActiveNow || it == "/") slashDismissed = false
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                // 进入编辑态时自动聚焦（否则键盘不弹，用户还得再点一下输入框）
                .focusRequester(inputFocus),
            textStyle = TextStyle(color = BrewTextBright, fontSize = 18.sp, lineHeight = 25.sp),
            cursorBrush = SolidColor(BrewChat),
            singleLine = false,
            maxLines = 4,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() }),
            decorationBox = { inner ->
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    // 单行（≤最小高度）时居中；多行后内容撑满，对齐方式不再起作用
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (input.isEmpty()) {
                        Text(
                            // 程序模式下提示语换成"发给程序"，读的人不用猜输入去哪了
                            text = if (programMode && programLabel != null) {
                                stringResource(R.string.chat_input_hint_program, programLabel)
                            } else {
                                stringResource(R.string.chat_input_hint)
                            },
                            color = BrewMuted,
                            fontSize = 18.sp,
                        )
                    }
                    inner()
                }
            },
        )
        DropdownMenu(
            // ⚠️ !slashActive："/foo@" 这种输入下两个菜单会同时展开（重叠 popup）
            expanded = input.endsWith("@") && !slashActive && !atDismissed && kbDocs.isNotEmpty(),
            onDismissRequest = { atDismissed = true },
            modifier = Modifier.widthIn(max = 280.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_at_kb_title),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            kbDocs.forEach { doc ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = doc.name,
                            color = BrewText,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                            contentDescription = null,
                            tint = BrewChat,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    onClick = {
                        onHaptic()
                        // 输入正以 @ 结尾：把「@」替换为「@文档名 」，保留一个空格方便继续输入
                        onInputChange(input.dropLast(1) + "@${doc.name} ")
                        atDismissed = true
                    },
                )
            }
        }
        // 「/」菜单：内置指令（点了直接执行）+ 已装技能（点了插入指引，用户接着打字）
        DropdownMenu(
            expanded = slashActive && !slashDismissed,
            onDismissRequest = { slashDismissed = true },
            modifier = Modifier.widthIn(max = 280.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_slash_title),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            val slashQuery = input.drop(1)
            val slashCommands = listOf(
                SlashCommand(stringResource(R.string.chat_slash_cmd_new), Icons.Filled.Add) {
                    ChatStateHolder.newSession()
                    onInputChange("")
                    slashDismissed = false
                },
                SlashCommand(stringResource(R.string.chat_slash_cmd_clear), Icons.Filled.Clear) {
                    if (ChatStateHolder.hasClearableContent()) onClearRequest()
                    else Toast.makeText(ctx, ctx.getString(R.string.chat_slash_clear_empty), Toast.LENGTH_SHORT).show()
                    onInputChange("")
                    slashDismissed = false
                },
                SlashCommand(
                    label = stringResource(R.string.chat_slash_cmd_temp),
                    icon = Icons.Outlined.VisibilityOff,
                    aliases = listOf("temp"),
                ) {
                    // 临时对话（不记忆本会话）：与 /temp 同义
                    val on = ChatStateHolder.toggleCurrentSessionNoMemory()
                    onInputChange("")
                    slashDismissed = false
                    Toast.makeText(
                        ctx,
                        ctx.getString(if (on) R.string.chat_temp_on_toast else R.string.chat_temp_off_toast),
                        Toast.LENGTH_SHORT,
                    ).show()
                },
                SlashCommand(stringResource(R.string.chat_slash_cmd_summary), Icons.Outlined.Summarize) {
                    onInputChange(ctx.getString(R.string.chat_slash_summary_prompt))
                    onSend()
                    slashDismissed = false
                },
                SlashCommand(
                    label = stringResource(R.string.chat_slash_cmd_plan),
                    // 清单图标（与输入栏上方的计划入口 PlanChip、过程里的 PLAN 步骤同款）：
                    // 原来用 MenuBook 与「知识库」按钮撞车（2026-12-17 用户反馈）。
                    icon = Icons.Outlined.Checklist,
                    aliases = listOf("plan"),
                ) {
                    // 计划模式（v12）：菜单项 = 切换当前会话只读期模式位（与手打 /plan 同义）。
                    // 不再自动发送固定提示词 —— 清空输入框，由用户直接说自己的任务。
                    val sid = ChatStateHolder.currentSessionId
                    val targetSid = if (sid.isNotBlank() && ChatStateHolder.sessions.any { it.id == sid }) {
                        sid
                    } else {
                        ChatStateHolder.newSession()
                    }
                    val on = !ChatStateHolder.sessionPlanMode(targetSid)
                    ChatStateHolder.setSessionPlanMode(targetSid, on)
                    onInputChange("")
                    slashDismissed = false
                    Toast.makeText(
                        ctx,
                        ctx.getString(
                            if (on) R.string.chat_plan_mode_on_toast else R.string.chat_plan_mode_exited_toast,
                        ),
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )

            // 输入 "/xxx" 时按名字/描述/别名过滤（没打完也能缩小范围）；裸 "/" 列全部
            val visibleCommands = if (slashQuery.isBlank()) {
                slashCommands
            } else {
                slashCommands.filter { cmd ->
                    cmd.label.contains(slashQuery) ||
                        cmd.aliases.any { it.contains(slashQuery, ignoreCase = true) }
                }
            }
            val visibleSkills = if (slashQuery.isBlank()) {
                slashSkills
            } else {
                slashSkills.filter { it.name.contains(slashQuery) || it.description.contains(slashQuery) }
            }
            val visibleWorkflows = if (slashQuery.isBlank()) {
                slashWorkflows
            } else {
                slashWorkflows.filter {
                    it.name.contains(slashQuery, ignoreCase = true) ||
                        it.description.contains(slashQuery, ignoreCase = true)
                }
            }
            // C3（2026-11-24）：插件命令（DshCommandLedger 台账）。台账不是 Compose 状态，
            // 菜单展开时读一次即可（命令注册发生在插件 load 时，非高频变化）。
            val pluginCommands = remember(slashActive) {
                if (slashActive) DshCommandDispatch.menuCommands() else emptyList()
            }
            val visiblePluginCmds = if (slashQuery.isBlank()) {
                pluginCommands
            } else {
                pluginCommands.filter {
                    it.name.contains(slashQuery, ignoreCase = true) ||
                        it.label.contains(slashQuery, ignoreCase = true) ||
                        it.description.contains(slashQuery, ignoreCase = true)
                }
            }
            if (visibleCommands.isEmpty() && visibleSkills.isEmpty() && visiblePluginCmds.isEmpty() &&
                visibleWorkflows.isEmpty()
            ) {
                Text(
                    text = stringResource(R.string.chat_slash_no_match),
                    color = BrewMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            visibleCommands.forEach { cmd ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "/${cmd.label}",
                            color = BrewText,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = cmd.icon,
                            contentDescription = null,
                            tint = BrewChat,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    onClick = {
                        onHaptic()
                        cmd.exec()
                    },
                )
            }
            visibleSkills.forEach { skill ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(
                                text = skill.name,
                                color = BrewText,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (skill.description.isNotBlank()) {
                                Text(
                                    text = skill.description,
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Extension,
                            contentDescription = null,
                            tint = BrewChat,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    onClick = {
                        onHaptic()
                        // 插入自然语言指引（不是裸 "/name"）—— 模型按技能名调 load_skill，
                        // 裸斜杠名没有对应约定，发过去只会让模型猜
                        onInputChange(ctx.getString(R.string.chat_slash_skill_insert, skill.name))
                        slashDismissed = false
                    },
                )
            }
            // 工作流快捷方式（2026-12-18）：点一项 = 把自然语言指引填进输入框（「请按工作流「X」执行：」），
            // 用户补一句具体目标即可发送，模型会调 apply_workflow_template 把步骤铺成任务计划。
            if (visibleWorkflows.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.chat_slash_workflow_title),
                    color = BrewMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                visibleWorkflows.forEach { wf ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = wf.name,
                                    color = BrewText,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = listOf(
                                        ctx.getString(R.string.chat_slash_workflow_steps_fmt, wf.steps.size),
                                        wf.description,
                                    ).filter { it.isNotBlank() }.joinToString(" · "),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Checklist,
                                contentDescription = null,
                                tint = BrewInfo,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        onClick = {
                            onHaptic()
                            onInputChange(ctx.getString(R.string.chat_slash_workflow_insert, wf.name))
                            slashDismissed = false
                        },
                    )
                }
            }
            // 插件命令（C3）：派发回插件所在表面执行；没有插件处理则把 /name 填进输入框
            // 让用户决定（不静默失败——"点了没反应"比"填进输入框"更糟）。
            visiblePluginCmds.forEach { cmd ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(
                                text = "/${cmd.name}",
                                color = BrewText,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = cmd.description.ifBlank { cmd.label },
                                color = BrewMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Terminal,
                            contentDescription = null,
                            tint = BrewInfo,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    onClick = {
                        onHaptic()
                        // C3（第十一批）：官方 CommandUiSpec 三步流程 ——
                        // prepare 问 kind → action 直接 run / popupSelect 先拉选项 → run。
                        // 插件没给 spec（kind=""）时 __dshRunCommand 回落 command/execute 约定。
                        DshCommandDispatch.prepare(cmd.surface, cmd.name) { kind ->
                            if (kind == "popupSelect") {
                                DshCommandDispatch.requestOptions(cmd.surface, cmd.name) { options ->
                                    if (options.isEmpty()) {
                                        // 插件没给选项（返回空/抛错/超时）：如实提示，不硬执行
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.chat_slash_plugin_cmd_no_options, cmd.name),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        slashDismissed = false
                                    } else {
                                        // 选项只有一个 ⇒ 免选择器直接执行（少一次点击）
                                        if (options.size == 1) {
                                            DshCommandDispatch.run(
                                                cmd.surface, cmd.name, options[0].id,
                                            ) { afterRun(cmd, it) }
                                        } else {
                                            pluginCmdOptions = cmd to options
                                            slashDismissed = true
                                        }
                                    }
                                }
                            } else {
                                DshCommandDispatch.run(cmd.surface, cmd.name, "") { afterRun(cmd, it) }
                            }
                        }
                    },
                )
            }
        }
        // C3（第十一批）：popupSelect 的选择器（官方 options() 拉来的候选项）。
        // 用 DropdownMenu 而不是 ModalBottomSheet：它锚在输入框旁、点外面即关，
        // 与 "/" 菜单同一交互族（用户不会觉得跳了一层）。
        val pending = pluginCmdOptions
        DropdownMenu(
            expanded = pending != null,
            onDismissRequest = { pluginCmdOptions = null },
            modifier = Modifier.widthIn(max = 280.dp),
        ) {
            pending?.let { (cmd, options) ->
                Text(
                    text = "/${cmd.name}",
                    color = BrewMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                options.forEach { opt ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = opt.label,
                                    color = BrewText,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (opt.description.isNotBlank()) {
                                    Text(
                                        text = opt.description,
                                        color = BrewMuted,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        onClick = {
                            onHaptic()
                            pluginCmdOptions = null
                            DshCommandDispatch.run(cmd.surface, cmd.name, opt.id) { afterRun(cmd, it) }
                        },
                    )
                }
            }
        }
    }
}

/** 解码桌宠皮肤 idle 帧作头像（56dp 足够，不采样直接解码），失败回落闪电图标。 */
private suspend fun decodePetAvatar(path: String): android.graphics.Bitmap? =
    withContext(Dispatchers.IO) {
        runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
    }

/**
 * 聊天背景层（2026-11-23 壁纸通道 P0）：
 * - 无激活壁纸：原样铺 BrewBg 纯色（观感零变化）；
 * - 有激活壁纸：按屏幕尺寸**降采样**解码（5MB jpg 直接全尺寸解码会吃掉几十 MB 堆内存，
 *   inSampleSize 是硬要求），ContentScale.Crop 铺满，再压一层 BrewBg scrim——
 *   气泡文字的可读性优先于壁纸的显示效果。
 */
@Composable
private fun ChatWallpaperLayer() {
    val wall = WallpaperStore.activeWallpaper
    if (wall == null) {
        Box(Modifier.fillMaxSize().background(BrewBg))
        return
    }
    val ctx = LocalContext.current
    var bmp by remember(wall.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(wall.id) {
        bmp = withContext(Dispatchers.IO) {
            val dm = ctx.resources.displayMetrics
            runCatching { WallpaperStore.decodeScaled(wall.imagePath, dm.widthPixels, dm.heightPixels) }.getOrNull()
        }
    }
    val bitmap = bmp
    if (bitmap == null) {
        // 解码中 / 解码失败：回落纯色（壁纸坏了就当没有，与桌宠皮肤同一条边界）
        Box(Modifier.fillMaxSize().background(BrewBg))
    } else {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
        // 阅读保护 scrim：压暗一层，聊天气泡文字仍可读
        Box(Modifier.fillMaxSize().background(BrewBg.copy(alpha = 0.55f)))
    }
}

/**
 * 主题环境层（2026-11-23 主题改造；2026-11-24 多皮肤拆包改版）：激活整套主题时叠加在
 * 壁纸之上、内容之下。两级渲染（线稿解码失败逐级回落，最差也有程序化兜底）：
 * ① 主题带背景线稿（skin-<key>-backdrop.img）→ 右锚整幅线稿（DSH backdropRight 同位）
 *    + 左下角共享线稿（backdropLeft）+ 阅读保护 scrim，主/副光斑呼吸辉光保留；
 * ② 无线稿 / 解码失败 → 原程序化双层六边形网格漂移（时间视差）+ 呼吸辉光。
 */
@Composable
private fun ThemeAmbientLayer() {
    val ctx = LocalContext.current
    var profile by remember { mutableStateOf<ThemeProfile?>(null) }
    LaunchedEffect(BrewThemeManager.activeCustomId) {
        val id = BrewThemeManager.activeCustomId
        profile = if (id == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching { ThemeStore.list(ctx).firstOrNull { it.id == id } }.getOrNull()
            }
        }
    }
    val p = profile ?: return
    val hex = p.colors["chat"] ?: return
    val accent = remember(hex) {
        runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrNull()
    } ?: return
    // ── 背景线稿解码（IO 线程；失败回落 null → 程序化网格）──
    val dm = ctx.resources.displayMetrics
    var backdropBmp by remember(p.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var backdropLeftBmp by remember(p.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(p.id, p.backdropPath, p.backdropLeftPath) {
        withContext(Dispatchers.IO) {
            backdropBmp = p.backdropPath?.let {
                runCatching { ThemeStore.decodeIcon(it, maxOf(dm.widthPixels, dm.heightPixels)) }.getOrNull()
            }
            // 角落线稿按 DSH 排版 210px 宽的显示尺寸解码（320x260 → 210dp 意象）
            backdropLeftBmp = p.backdropLeftPath?.let {
                runCatching { ThemeStore.decodeIcon(it, (210f * dm.density).toInt().coerceAtLeast(210)) }.getOrNull()
            }
        }
    }
    val infinite = rememberInfiniteTransition(label = "themeAmbient")
    // 呼吸：3.2s 往返的柔和起伏（辉光透明度调制）
    val breathe by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(3200, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "breathe",
    )
    val backdrop = backdropBmp
    Box(Modifier.fillMaxSize()) {
        if (backdrop != null) {
            // 主线稿：右锚满高（DSH CSS `right -24px top 52px / auto 100%-72px` 的近似对位）
            Image(
                bitmap = backdrop.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                alignment = Alignment.CenterEnd,
                contentScale = ContentScale.FillHeight,
            )
            // 阅读保护 scrim：线稿是满幅艺术层，压一层底色保气泡文字可读
            Box(
                Modifier
                    .matchParentSize()
                    .background(BrewBg.copy(alpha = 0.25f)),
            )
        }
        backdropLeftBmp?.let { corner ->
            // 角落线稿：左下（DSH CSS `left 18px bottom 96px / 210px auto` 同位）
            Image(
                bitmap = corner.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 18.dp, bottom = 96.dp)
                    .width(210.dp),
                contentScale = ContentScale.Fit,
            )
        }
        // 辉光/网格层：有线稿时只画呼吸光斑，无线稿时六边形网格也一起画（程序化兜底）
        val drift by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(26000, easing = LinearEasing)),
            label = "drift",
        )
        Canvas(Modifier.matchParentSize()) {
            if (backdrop == null) {
                // 层1：六边形网格，右下慢漂
                drawHexGrid(
                    r = 64.dp.toPx(),
                    dx = drift * 64.dp.toPx() * 6f,
                    dy = drift * 64.dp.toPx() * 3.4f,
                    color = accent.copy(alpha = 0.06f),
                    stroke = 1.dp.toPx(),
                )
                // 层2：稀疏大网格，反向漂移 → 时间视差
                drawHexGrid(
                    r = 116.dp.toPx(),
                    dx = -drift * 116.dp.toPx() * 4.8f,
                    dy = drift * 116.dp.toPx() * 2.6f,
                    color = accent.copy(alpha = 0.045f),
                    stroke = 1.dp.toPx(),
                )
            }
            // 辉光：右上主光斑 + 左下呼应光斑，透明度随呼吸起伏
            val glow = 0.5f + 0.5f * breathe
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.17f * glow), Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height * 0.10f),
                    radius = size.maxDimension * 0.72f,
                ),
            )
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.11f * glow), Color.Transparent),
                    center = Offset(size.width * 0.08f, size.height * 0.92f),
                    radius = size.maxDimension * 0.55f,
                ),
            )
        }
    }
}

/** 平铺六边形网格（flat-top，列错半格）：绘制区外扩两格，漂移相位取模防越画越大。 */
private fun DrawScope.drawHexGrid(r: Float, dx: Float, dy: Float, color: Color, stroke: Float) {
    val w = 1.5f * r
    val h = sqrt(3f) * r
    val offX = -((dx % w) + w) % w
    val offY = -((dy % h) + h) % h
    var col = 0
    var x = offX - w * 2f
    while (x < size.width + w * 2f) {
        var y = offY - h * 2f + if (col % 2 == 1) h / 2f else 0f
        while (y < size.height + h * 2f) {
            drawHexagon(x, y, r * 0.92f, color, stroke)
            y += h
        }
        x += w
        col++
    }
}

/** 单个六边形描边（flat-top 六顶点闭合路径）。 */
private fun DrawScope.drawHexagon(cx: Float, cy: Float, r: Float, color: Color, strokeW: Float) {
    val path = Path()
    for (i in 0 until 6) {
        val ang = Math.PI / 3.0 * i
        val px = cx + (r * cos(ang)).toFloat()
        val py = cy + (r * sin(ang)).toFloat()
        if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
    }
    path.close()
    drawPath(path, color, style = Stroke(strokeW))
}
