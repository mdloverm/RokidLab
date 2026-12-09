package com.rokidlab.phone.guide

import android.content.Context
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokidlab.phone.R
import com.rokidlab.phone.design.*
import com.rokidlab.phone.store.NavPage
import com.svenjacobs.reveal.Key
import com.svenjacobs.reveal.RevealOverlayArrangement
import com.svenjacobs.reveal.RevealOverlayScope
import com.svenjacobs.reveal.RevealShape
import com.svenjacobs.reveal.RevealState
import com.svenjacobs.reveal.revealable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

// ════════════════════════════════════════════════════════════════
//  使用教学 · 真实界面聚光灯引导（svenjacobs/reveal）
//
//  设计原则（2026-12-08 重构）：
//   - 以「乐奇聊天 / Agent」为教学重点（12 步），其余页面只挑入口级重点；
//   - 自动切页 = 安全点击（无副作用）；安装/卸载等高危操作只高亮不代点；
//   - 弹窗 / 全屏子页是独立窗口，聚光灯盖不住，均不进入，只用气泡文字说明；
//   - 每章可「跳过本节」，设置 → 使用教学 可随时重播。
// ════════════════════════════════════════════════════════════════

/** 章节：按页面分组，气泡显示章节名，支持整章跳过 */
internal enum class TourChapter(val titleRes: Int) {
    WELCOME(R.string.tour_chapter_welcome),
    CHAT(R.string.tour_chapter_chat),
    STORE(R.string.tour_chapter_store),
    TOOLS(R.string.tour_chapter_tools),
    GAMEPAD(R.string.tour_chapter_gamepad),
    SETTINGS(R.string.tour_chapter_settings),
    ENDING(R.string.tour_chapter_ending),
}

/** 整页卡片类型：欢迎页 / 页面介绍卡 / 收尾页（均不使用聚光灯） */
internal enum class TourCard {
    NONE,
    WELCOME,
    INTRO,
    ENDING,
}

/** 被高亮的真实控件 key，需与界面上的 [Modifier.revealable] 一一对应 */
internal enum class TourKey {
    // 首尾整页卡
    WELCOME,
    ENDING,

    // 底部导航
    NAV_CHAT,
    NAV_STORE,
    NAV_TOOLS,
    NAV_GAMEPAD,
    NAV_SETTINGS,

    // 乐奇聊天（Agent 重点）
    CHAT_TITLE,
    CHAT_SIDE_PANEL,
    CHAT_LOCAL_ONLY,
    CHAT_AMBIENT,
    CHAT_CLEAR,
    CHAT_AI_SETTINGS,
    CHAT_PROVIDER,
    CHAT_THINK,
    CHAT_PHOTO,
    CHAT_KB,
    CHAT_PROACTIVE,
    CHAT_ATTACH,
    CHAT_SEND,

    // 应用商店（第一步高亮底部导航 NAV_STORE）
    STORE_DETAIL,

    // 乐奇工具
    TOOLS_MIRROR,
    TOOLS_CAST,
    TOOLS_RECORD,
    TOOLS_FILES,
    TOOLS_ADB,

    // 蓝牙手柄（第一步高亮底部导航 NAV_GAMEPAD）
    GAMEPAD_INSIDE,

    // 设置
    SETTINGS_LANG,
    SETTINGS_THEME,
    SETTINGS_SPONSOR,
}

internal data class TourStep(
    val key: TourKey,
    val chapter: TourChapter,
    val page: NavPage,
    val titleRes: Int,
    val descRes: Int,
    /** 整页卡片类型；NONE = 正常聚光灯高亮 */
    val card: TourCard = TourCard.NONE,
    /** 卡片内展示「居中大箭头右滑」动画（侧边栏手势提示） */
    val swipeHint: Boolean = false,
    /** 气泡位置：true = 屏幕上方（适合底部导航/输入栏），false = 屏幕下方（适合顶栏/上部卡片） */
    val bubbleAtTop: Boolean = true,
    /** 定位高亮前的等待（滚动/开页等需要先完成布局的场景） */
    val preDelayMs: Long = 0L,
    /** 分页要点：非空时气泡按页轮播介绍（用于不便真实进入的二级页面内容） */
    val hints: List<TourHint> = emptyList(),
)

internal val featureTourSteps = listOf(
    // ══ 〇、欢迎页 ══
    TourStep(
        key = TourKey.WELCOME,
        chapter = TourChapter.WELCOME,
        page = NavPage.CHAT,
        titleRes = R.string.tour_welcome_title,
        descRes = R.string.tour_welcome_desc,
        card = TourCard.WELCOME,
    ),
    // ══ 一、乐奇聊天 / Agent ══
    TourStep(
        key = TourKey.NAV_CHAT,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_step_chat_title,
        descRes = R.string.tour_step_chat_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.CHAT_SIDE_PANEL,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_side_panel_title,
        descRes = R.string.tour_chat_side_panel_desc,
        card = TourCard.INTRO,
        swipeHint = true,
    ),
    TourStep(
        key = TourKey.CHAT_TITLE,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_sessions_title,
        descRes = R.string.tour_chat_sessions_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.CHAT_LOCAL_ONLY,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_local_title,
        descRes = R.string.tour_chat_local_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.CHAT_AMBIENT,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_ambient_title,
        descRes = R.string.tour_chat_ambient_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.CHAT_CLEAR,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_clear_title,
        descRes = R.string.tour_chat_clear_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.CHAT_AI_SETTINGS,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_ai_title,
        descRes = R.string.tour_chat_ai_desc,
        bubbleAtTop = false,
        hints = listOf(
            TourHint(R.string.tour_ai_hint_model_title, R.string.tour_ai_hint_model_desc),
            TourHint(R.string.tour_ai_hint_dialog_title, R.string.tour_ai_hint_dialog_desc),
            TourHint(R.string.tour_ai_hint_memory_title, R.string.tour_ai_hint_memory_desc),
            TourHint(R.string.tour_ai_hint_mcp_title, R.string.tour_ai_hint_mcp_desc),
            TourHint(R.string.tour_ai_hint_aiui_title, R.string.tour_ai_hint_aiui_desc),
            TourHint(R.string.tour_ai_hint_voice_title, R.string.tour_ai_hint_voice_desc),
        ),
    ),
    TourStep(
        key = TourKey.CHAT_PROVIDER,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_provider_title,
        descRes = R.string.tour_chat_provider_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.CHAT_THINK,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_think_title,
        descRes = R.string.tour_chat_think_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.CHAT_PHOTO,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_photo_title,
        descRes = R.string.tour_chat_photo_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.CHAT_KB,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_kb_title,
        descRes = R.string.tour_chat_kb_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.CHAT_PROACTIVE,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_proactive_title,
        descRes = R.string.tour_chat_proactive_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.CHAT_ATTACH,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_attach_title,
        descRes = R.string.tour_chat_attach_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.CHAT_SEND,
        chapter = TourChapter.CHAT,
        page = NavPage.CHAT,
        titleRes = R.string.tour_chat_send_title,
        descRes = R.string.tour_chat_send_desc,
        bubbleAtTop = true,
    ),

    // ══ 二、应用商店（2 步：页面介绍 → 应用列表/详情介绍） ══
    TourStep(
        key = TourKey.NAV_STORE,
        chapter = TourChapter.STORE,
        page = NavPage.STORE,
        titleRes = R.string.tour_store_intro_title,
        descRes = R.string.tour_store_intro_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.STORE_DETAIL,
        chapter = TourChapter.STORE,
        page = NavPage.STORE,
        titleRes = R.string.tour_store_detail_title,
        descRes = R.string.tour_store_detail_desc,
        preDelayMs = 300L,
        bubbleAtTop = true,
        hints = listOf(
            TourHint(R.string.tour_store_hint_info_title, R.string.tour_store_hint_info_desc),
            TourHint(R.string.tour_store_hint_install_title, R.string.tour_store_hint_install_desc),
            TourHint(R.string.tour_store_hint_manage_title, R.string.tour_store_hint_manage_desc),
        ),
    ),

    // ══ 三、乐奇工具 ══
    TourStep(
        key = TourKey.NAV_TOOLS,
        chapter = TourChapter.TOOLS,
        page = NavPage.LEQI_TOOLS,
        titleRes = R.string.tour_step_tools_title,
        descRes = R.string.tour_step_tools_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.TOOLS_MIRROR,
        chapter = TourChapter.TOOLS,
        page = NavPage.LEQI_TOOLS,
        titleRes = R.string.tour_tools_mirror_title,
        descRes = R.string.tour_tools_mirror_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.TOOLS_CAST,
        chapter = TourChapter.TOOLS,
        page = NavPage.LEQI_TOOLS,
        titleRes = R.string.tour_tools_cast_title,
        descRes = R.string.tour_tools_cast_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.TOOLS_RECORD,
        chapter = TourChapter.TOOLS,
        page = NavPage.LEQI_TOOLS,
        titleRes = R.string.tour_tools_record_title,
        descRes = R.string.tour_tools_record_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.TOOLS_FILES,
        chapter = TourChapter.TOOLS,
        page = NavPage.LEQI_TOOLS,
        titleRes = R.string.tour_tools_files_title,
        descRes = R.string.tour_tools_files_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.TOOLS_ADB,
        chapter = TourChapter.TOOLS,
        page = NavPage.LEQI_TOOLS,
        titleRes = R.string.tour_tools_adb_title,
        descRes = R.string.tour_tools_adb_desc,
        bubbleAtTop = true,
    ),

    // ══ 四、蓝牙手柄（2 步：连接 → 进入控制后的介绍） ══
    TourStep(
        key = TourKey.NAV_GAMEPAD,
        chapter = TourChapter.GAMEPAD,
        page = NavPage.HID_GAMEPAD,
        titleRes = R.string.tour_gamepad_connect_title,
        descRes = R.string.tour_gamepad_connect_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.GAMEPAD_INSIDE,
        chapter = TourChapter.GAMEPAD,
        page = NavPage.HID_GAMEPAD,
        titleRes = R.string.tour_gamepad_inside_title,
        descRes = R.string.tour_gamepad_inside_desc,
        bubbleAtTop = false,
        hints = listOf(
            TourHint(R.string.tour_gamepad_hint_layout_title, R.string.tour_gamepad_hint_layout_desc),
            TourHint(R.string.tour_gamepad_hint_mouse_title, R.string.tour_gamepad_hint_mouse_desc),
        ),
    ),

    // ══ 五、设置（只讲重点，不逐卡） ══
    TourStep(
        key = TourKey.NAV_SETTINGS,
        chapter = TourChapter.SETTINGS,
        page = NavPage.SETTINGS,
        titleRes = R.string.tour_step_settings_title,
        descRes = R.string.tour_step_settings_desc,
        bubbleAtTop = true,
    ),
    TourStep(
        key = TourKey.SETTINGS_LANG,
        chapter = TourChapter.SETTINGS,
        page = NavPage.SETTINGS,
        titleRes = R.string.tour_settings_lang_title,
        descRes = R.string.tour_settings_lang_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.SETTINGS_THEME,
        chapter = TourChapter.SETTINGS,
        page = NavPage.SETTINGS,
        titleRes = R.string.tour_settings_theme_title,
        descRes = R.string.tour_settings_theme_desc,
        bubbleAtTop = false,
    ),
    TourStep(
        key = TourKey.SETTINGS_SPONSOR,
        chapter = TourChapter.SETTINGS,
        page = NavPage.SETTINGS,
        titleRes = R.string.tour_settings_sponsor_title,
        descRes = R.string.tour_settings_sponsor_desc,
        // 赞助卡在设置页底部：先滚动到位再定位高亮，气泡放上方不挡卡片
        preDelayMs = 600L,
        bubbleAtTop = true,
    ),

    // ══ 五、收尾页 ══
    TourStep(
        key = TourKey.ENDING,
        chapter = TourChapter.ENDING,
        page = NavPage.SETTINGS,
        titleRes = R.string.tour_ending_title,
        descRes = R.string.tour_ending_desc,
        card = TourCard.ENDING,
    ),
)

/** 统一的高亮修饰符：各页面只加这一行，未来升级 reveal 只改这里 */
internal fun Modifier.tourSpot(
    key: TourKey,
    state: RevealState,
    shape: RevealShape = RevealShape.RoundRect(12.dp),
): Modifier = revealable(
    key = key,
    state = state,
    shape = shape,
    padding = PaddingValues(3.dp),
)

/** 只看过一次就不再自动播放（设置页仍可手动重播） */
internal object TourPrefs {
    private const val PREFS_NAME = "rokidbrew_preferences"
    private const val KEY_SEEN = "feature_tour_seen"

    fun seen(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_SEEN, false)

    fun markSeen(ctx: Context) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEEN, true)
            .apply()
    }
}

@Stable
internal class FeatureTourState {
    var active by mutableStateOf(false)
    var index by mutableIntStateOf(0)
        private set

    /** 当前步骤内的分页序号（hints 分页介绍） */
    var page by mutableIntStateOf(0)
        private set

    /** 当前正在演示的步骤（未播放时为 null） */
    val current: TourStep?
        get() = if (active) featureTourSteps.getOrNull(index) else null

    fun start() {
        index = 0
        page = 0
        active = true
    }

    /** 点击继续：先把当前步骤的分页要点翻完，最后一页再进入下一步 */
    fun advance() {
        if (!active) return
        val step = featureTourSteps.getOrNull(index) ?: return
        if (page < step.hints.lastIndex) {
            page += 1
            return
        }
        page = 0
        index += 1
    }

    /**
     * 跳过本章：从**当前位置往后**找下一个章节的第一步。
     * 注意不能从 0 开始找 —— 第 0 步是欢迎页（另一个章节），
     * 那样任何章节跳都会命中 0，表现为“一下跳完”。
     */
    fun skipChapter() {
        if (!active) return
        page = 0
        val chapter = featureTourSteps.getOrNull(index)?.chapter ?: return
        val next = (index + 1 until featureTourSteps.size)
            .firstOrNull { featureTourSteps[it].chapter != chapter }
        index = next ?: featureTourSteps.size
    }

    /** 直接结束教程（欢迎页「跳过」） */
    fun skipAll() {
        page = 0
        index = featureTourSteps.size
    }
}

@Composable
internal fun rememberFeatureTourState(): FeatureTourState = remember { FeatureTourState() }

/**
 * 自动播放驱动：切到目标页 → 等目标控件注册 → 停留 → 下一幕。
 * 用户点高亮区/遮罩时调用 [FeatureTourState.advance] 立即推进。
 */
@Composable
internal fun FeatureTourDriver(
    state: FeatureTourState,
    revealState: RevealState,
    onNavigate: (NavPage) -> Unit,
    onFinished: () -> Unit,
) {
    LaunchedEffect(state.active, state.index) {
        if (!state.active) {
            revealState.hide()
            return@LaunchedEffect
        }
        val stepIndex = state.index
        if (stepIndex > featureTourSteps.lastIndex) {
            revealState.hide()
            state.active = false
            onFinished()
            return@LaunchedEffect
        }
        val step = featureTourSteps[stepIndex]
        // 进入新步骤先收起上一步高亮，避免切页/滚动时旧框残留在错误位置
        revealState.hide()
        // 安全步骤：直接切页（等价于真点底部导航，无副作用）
        onNavigate(step.page)
        // 需要先滚动/开页的步骤：留出布局时间，否则高亮会落在旧坐标
        if (step.preDelayMs > 0) delay(step.preDelayMs)
        // 整页卡片步骤不选框，只由 TourIntroOverlay 展示卡片
        if (step.card == TourCard.NONE) {
            // 目标控件在页面切换后 1~2 帧才完成布局，轮询等待注册
            var registered = false
            repeat(25) {
                if (!registered) {
                    registered = revealState.tryReveal(step.key)
                    if (!registered) delay(80)
                }
            }
            if (!registered) {
                state.advance()
                return@LaunchedEffect
            }
        }
        // 只点击继续：不再自动推进，等用户点高亮区/遮罩/介绍卡
        snapshotFlow { state.index to state.active }
            .first { it.first != stepIndex || !it.second }
    }
}

/** 高亮区旁的气泡说明（渲染在 reveal 遮罩之上） */
@Composable
internal fun RevealOverlayScope.FeatureTourBubble(key: Key, state: FeatureTourState) {
    val stepIndex = featureTourSteps.indexOfFirst { it.key == key }
    if (stepIndex < 0) return
    val step = featureTourSteps[stepIndex]
    val ctx = LocalContext.current
    val color = chapterColor(step.chapter)
    // 分页要点：只由点击驱动（点击先翻页，翻完再进入下一步）
    val hints = step.hints
    val hintIndex = if (hints.isEmpty()) 0 else state.page.coerceAtMost(hints.lastIndex)
    val pageTitle = if (hints.isEmpty()) null else ctx.getString(hints[hintIndex].titleRes)
    val pageDesc = if (hints.isEmpty()) ctx.getString(step.descRes) else ctx.getString(hints[hintIndex].descRes)
    val counterText = if (hints.isEmpty()) {
        ctx.getString(R.string.tour_step_counter, stepIndex + 1, featureTourSteps.size)
    } else {
        ctx.getString(R.string.tour_step_counter, hintIndex + 1, hints.size)
    }
    Column(
        modifier = Modifier
            .align(
                verticalArrangement = if (step.bubbleAtTop) {
                    RevealOverlayArrangement.Top
                } else {
                    RevealOverlayArrangement.Bottom
                },
                horizontalAlignment = Alignment.CenterHorizontally,
                confineWidth = false,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .widthIn(max = 320.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(BrewPanel)
            .border(1.5.dp, color.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(color))
            Spacer(Modifier.width(6.dp))
            Text(
                text = ctx.getString(step.titleRes),
                color = BrewTextBright,
                fontSize = 14.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = counterText,
                color = BrewMuted,
                fontSize = 10.sp,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = ctx.getString(step.chapter.titleRes),
            color = color.copy(alpha = 0.85f),
            fontSize = 9.sp,
            letterSpacing = 1.sp,
        )
        Spacer(Modifier.height(7.dp))
        if (pageTitle != null) {
            Text(
                text = pageTitle,
                color = BrewTextBright,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(3.dp))
        }
        Text(
            text = pageDesc,
            color = BrewText,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        if (hints.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                hints.indices.forEach { i ->
                    Box(
                        Modifier
                            .size(width = if (i == hintIndex) 14.dp else 6.dp, height = 4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (i <= hintIndex) color else BrewMuted.copy(alpha = 0.3f)),
                    )
                }
            }
        }
        Spacer(Modifier.height(9.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (hints.isNotEmpty() && state.page < hints.lastIndex) {
                    ctx.getString(R.string.tour_tap_next)
                } else {
                    ctx.getString(R.string.tour_tap_hint)
                },
                color = BrewMuted,
                fontSize = 9.sp,
                letterSpacing = 1.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = ctx.getString(R.string.tour_skip_chapter),
                color = color,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { state.skipChapter() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

private fun chapterColor(chapter: TourChapter): Color = when (chapter) {
    TourChapter.WELCOME -> BrewChat
    TourChapter.CHAT -> BrewChat
    TourChapter.STORE -> BrewCoral
    TourChapter.TOOLS -> BrewTeal
    TourChapter.GAMEPAD -> BrewPink
    TourChapter.SETTINGS -> BrewMagenta
    TourChapter.ENDING -> BrewSuccess
}

/**
 * 整页卡片（欢迎页 / 页面介绍卡 / 收尾页）：不圈任何控件，避免多出莫名的高亮框；
 * 点击卡片或主按钮继续，欢迎页可跳过，收尾页可再看一遍。
 */
@Composable
internal fun TourIntroOverlay(state: FeatureTourState, modifier: Modifier = Modifier) {
    val step = state.current ?: return
    if (step.card == TourCard.NONE) return
    val ctx = LocalContext.current
    val color = chapterColor(step.chapter)
    val items: List<Pair<String, String>> = when (step.card) {
        TourCard.WELCOME -> listOf(
            ctx.getString(R.string.tour_welcome_item_chat_title) to ctx.getString(R.string.tour_welcome_item_chat_desc),
            ctx.getString(R.string.tour_welcome_item_store_title) to ctx.getString(R.string.tour_welcome_item_store_desc),
            ctx.getString(R.string.tour_welcome_item_tools_title) to ctx.getString(R.string.tour_welcome_item_tools_desc),
            ctx.getString(R.string.tour_welcome_item_gamepad_title) to ctx.getString(R.string.tour_welcome_item_gamepad_desc),
        )
        TourCard.ENDING -> listOf(
            ctx.getString(R.string.tour_ending_item_replay_title) to ctx.getString(R.string.tour_ending_item_replay_desc),
            ctx.getString(R.string.tour_ending_item_connect_title) to ctx.getString(R.string.tour_ending_item_connect_desc),
            ctx.getString(R.string.tour_ending_item_help_title) to ctx.getString(R.string.tour_ending_item_help_desc),
        )
        else -> emptyList()
    }
    val pill = when (step.card) {
        TourCard.WELCOME -> ctx.getString(R.string.tour_welcome_pill, featureTourSteps.size - 2)
        TourCard.ENDING -> ctx.getString(R.string.tour_ending_pill)
        else -> null
    }
    val primaryText = when (step.card) {
        TourCard.WELCOME -> ctx.getString(R.string.tour_welcome_start)
        TourCard.ENDING -> ctx.getString(R.string.tour_ending_done)
        else -> ctx.getString(R.string.tour_tap_hint)
    }
    val ghostText = when (step.card) {
        TourCard.WELCOME -> ctx.getString(R.string.tour_welcome_skip)
        TourCard.ENDING -> ctx.getString(R.string.tour_ending_replay)
        else -> null
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f))
            .clickable { state.advance() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 340.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(BrewPanel)
                .border(1.5.dp, color.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                .padding(18.dp),
        ) {
            if (pill != null) {
                Text(
                    text = pill,
                    color = color,
                    fontSize = 10.sp,
                    letterSpacing = 1.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .border(1.dp, color.copy(alpha = 0.4f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                Spacer(Modifier.height(10.dp))
            }
            if (step.swipeHint) {
                SwipeRightArrowHint(color = color)
                Spacer(Modifier.height(12.dp))
            }
            Text(
                text = ctx.getString(step.titleRes),
                color = BrewTextBright,
                fontSize = 17.sp,
                fontWeight = FontWeight.Black,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = ctx.getString(step.descRes),
                color = BrewText,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
            if (items.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                items.forEachIndexed { i, item ->
                    if (i > 0) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(BrewBorder))
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                        Box(
                            Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(color),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                text = item.first,
                                color = BrewTextBright,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = item.second,
                                color = BrewMuted,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(color.copy(alpha = 0.18f))
                    .border(1.dp, color.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                    .clickable { state.advance() }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = primaryText,
                    color = color,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (ghostText != null) {
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (step.card == TourCard.WELCOME) state.skipAll() else state.start()
                        }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = ghostText, color = BrewMuted, fontSize = 11.sp)
                }
            }
        }
    }
}

/**
 * 居中大箭头「往右滑」手势提示。
 * 颜色全部取主题色（传入的 [color] 为当前章节色 = BrewChat），不写死任何色值。
 *
 * 动效（对齐大厂手势教学：指示器 + 缓动 + 停住再淡出）：
 *  1. 箭头向右推一段，途中轻微压扁再回弹（squash & stretch）；
 *  2. 背后一圈光环同步扩散淡出；
 *  3. 结束时停在终点淡出，而不是匀速循环。
 */
@Composable
private fun SwipeRightArrowHint(color: Color) {
    val transition = rememberInfiniteTransition(label = "swipeHint")
    val cycle = 2800

    val dx by transition.animateFloat(
        initialValue = 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = cycle
                0f at 0
                0f at 140
                17f at 1232
                22f at 1456
                28f at 1736
                34f at 2240
                34f at 2576
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "swipeDx",
    )
    val alpha by transition.animateFloat(
        initialValue = 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = cycle
                0f at 0
                0f at 140
                1f at 392
                1f at 2240
                0f at 2576
                0f at cycle
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "swipeAlpha",
    )
    val squeeze by transition.animateFloat(
        initialValue = 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = cycle
                1f at 0
                1f at 1232
                0.95f at 1456
                1.02f at 1736
                1f at 1904
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "swipeSqueeze",
    )
    val haloScale by transition.animateFloat(
        initialValue = 0.76f,
        targetValue = 0.76f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 2600
                0.76f at 0
                1.06f at 1820
                1.06f at 2600
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "haloScale",
    )
    val haloAlpha by transition.animateFloat(
        initialValue = 0.5f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 2600
                0.5f at 0
                0f at 1820
                0f at 2600
            },
            repeatMode = RepeatMode.Restart,
            initialStartOffset = StartOffset(0),
        ),
        label = "haloAlpha",
    )

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.height(120.dp)) {
            Canvas(Modifier.size(150.dp)) {
                drawCircle(
                    color = color.copy(alpha = haloAlpha),
                    radius = size.minDimension / 2f * haloScale,
                    style = Stroke(width = 1.5.dp.toPx()),
                )
            }
            Canvas(
                modifier = Modifier
                    .size(width = 124.dp, height = 82.dp)
                    .graphicsLayer {
                        translationX = dx.dp.toPx()
                        scaleX = squeeze
                    },
            ) {
                val s = size.width / 124f
                drawLine(
                    color = color.copy(alpha = alpha),
                    start = Offset(14f * s, 41f * s),
                    end = Offset(74f * s, 41f * s),
                    strokeWidth = 13f * s,
                    cap = StrokeCap.Round,
                )
                val head = Path().apply {
                    moveTo(62f * s, 15f * s)
                    lineTo(96f * s, 41f * s)
                    lineTo(62f * s, 67f * s)
                    close()
                }
                drawPath(head, color.copy(alpha = alpha))
                drawPath(
                    path = head,
                    color = color.copy(alpha = alpha),
                    style = Stroke(
                        width = 12f * s,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = LocalContext.current.getString(R.string.tour_swipe_right_hint),
            color = BrewMuted,
            fontSize = 10.sp,
            letterSpacing = 3.sp,
        )
    }
}

/**
 * 教学要点：用于「不便真实进入」的二级页面内容。
 * 气泡按页轮播这些要点，不打开任何弹窗/子页面。
 */
internal data class TourHint(val titleRes: Int, val descRes: Int)
