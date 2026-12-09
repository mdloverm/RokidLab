package com.rokidlab.phone.store

import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.AgentStep
import com.rokidlab.phone.ai.FailedStepRetry
import com.rokidlab.phone.ai.StepIconMap
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.tools.GlassHudToolProvider
import com.rokidlab.phone.design.BrewAmber
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewDim
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewPanelAlt
import com.rokidlab.phone.design.BrewRadiusLarge
import com.rokidlab.phone.design.BrewRadiusSmall
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewSuccess
import com.rokidlab.phone.design.BrewText
import com.rokidlab.phone.design.BrewTextBright
import com.rokidlab.phone.platform.InteractiveRunManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ===== 对话气泡 =====
@Composable
internal fun ChatBubble(
    msg: ChatMsg,
    /**
     * 点气泡内「···」时的回调（复制 / 编辑重发 / 重新生成 / 删除）。
     * 传 null 表示不显示操作入口（状态气泡与旧调用点）。
     */
    onActions: (() -> Unit)? = null,
    /**
     * 点喇叭 = 用当前音色播报本条 AI 回复（云萌 = 手机出声；默认 = 眼镜端离线 TTS）。
     * 传 null 表示不显示播放按钮（状态气泡 / 用户消息 / 旧调用点）。
     */
    onSpeak: (() -> Unit)? = null,
    /** 本条是否正在播报中（喇叭高亮；再点一次 = 停止） */
    speaking: Boolean = false,
    /**
     * 点**用户发言**气泡本体的回调 = 编辑重发（进入输入框就地编辑）。
     *
     * 传 null 表示这条不可编辑（AI 消息 / 状态气泡 / 正在发送中）。
     * 只挂单击，不挂长按：正文在 `SelectionContainer` 里，长按会被"选字"吃掉。
     */
    onClickUser: (() -> Unit)? = null,
    /**
     * 「过程」区块**默认**是否展开（设置页里的「展开过程」，默认 true）。
     *
     * 语义＝**默认值**，不是"初始值快照"：用户在这张卡标题上点过之后以他的手动操作为准，
     * 没动过的卡片则实时跟随本值（两层状态见 [TraceBlock]）—— 否则设置页改了聊天窗口不响应。
     */
    expandTrace: Boolean = true,
    /**
     * 本条是失败提示条时的一键重试回调（复用「重新生成」链路）。
     * 传 null 不显示重试入口。专业 Agent 的失败气泡都带内联重试 —— 补救不该藏在菜单里。
     */
    onRetry: (() -> Unit)? = null,
    /**
     * nerv 排版（2026-11-24 多皮肤拆包）：激活主题 layoutStyle=="nerv" 时为 true。
     * 用户气泡 = 直角 + 左侧 2px 强调色条 + 深色底板（DSH eva 的 briefing 样式：
     * `border-radius:0 12px 0 12px; border-left:2px solid accent` + plate 底）。
     * false = 默认排版，观感零变化。
     */
    nerv: Boolean = false,
    /**
     * 本条是**最新一轮且该轮已完成**（第十二批）：插件「回合尾巴」seat 的挂载判据。
     *
     * 为什么要外部传：ChatBubble 不知道"哪条在流式"（它只看单条消息）。
     * 官方 turnTail 每轮都渲染，Lab 只给最新完成的这一轮挂 WebView（限额见
     * [ChatTurnTailSeat] KDoc）——判据必须由有全局视图的 ChatScreen 给。
     */
    isLatestTurn: Boolean = false,
    /**
     * 本条回复被中断/截断（事件流 `AssistantMessage.partial=true`）。
     *
     * 2026-11-29 P1-8：此前「（半截）」只在诊断弹层显示，用户在对话气泡里看到的半截回答
     * 与完整回答长得一样，容易误以为是完整回复。这里在气泡底部加一个轻量标记
     *（复用 `trace_partial_suffix` 文案，10.sp 弱色，不影响排版）。
     * 由 ChatScreen 按本轮事件流的 partial 状态传入；默认 false = 旧行为不变。
     */
    partial: Boolean = false,
    /**
     * 版本翻页回调（P2b ‹N/N›）：AI 回复有多个重新生成版本时，气泡下方显示翻页器，
     * 参数 = 目标版本位置（0..versions.size，versions.size = 最新一版）。
     * 传 null 不显示（用户消息 / 旧调用点）。
     */
    onSwitchVersion: ((Int) -> Unit)? = null,
    /**
     * C2 失败步骤单步重试：点失败工具行上的「重试」时回调，参数 = 那一步。
     * 传 null 不显示重试入口（只有只读工具的失败步骤会显示，判定在同文件内做）。
     */
    onRetryStep: ((AgentStep) -> Unit)? = null,
    /** 正在重试的步骤 key（该行显示「重试中」并禁用按钮，防重复点） */
    retryingKey: String? = null,
) {
    val ctx = LocalContext.current
    // HUD 预览卡「关闭」用：收起眼镜端是 Binder 下行（可能含拉活等待），必须离开主线程
    val previewCloseScope = rememberCoroutineScope()
    val isUser = msg.isUser
    val haptic = LocalHapticFeedback.current
    fun hapticTick() = haptic.performHapticFeedback(HapticFeedbackType.LongPress)

    // 流程状态消息：居中灰字，无气泡
    if (msg.isStatus) {
        Text(
            text = msg.content,
            color = BrewMuted,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
        )
        return
    }

    // 运行卡片（本地交互式程序输出流）：等宽块 + 语言标签，滚动跟随最新行
    if (msg.runId != null) {
        RunOutputCard(msg)
        return
    }

    // 圆角接**全局刻度**（UI-DESIGN.md §1.4）：大角 = BrewShapeLarge(16dp)、
    // 指向说话人的那个小角 = BrewShapeSmall(4dp)。原先硬编码数字，刻度一改就掉队。
    // nerv 排版：用户气泡直角化（DSH eva CSS `0 12px 0 12px`：左上/右下收直角）
    val nervUser = nerv && isUser
    val bubbleShape = if (isUser) {
        if (nerv) {
            RoundedCornerShape(0.dp, BrewRadiusLarge, 0.dp, BrewRadiusLarge)
        } else {
            RoundedCornerShape(BrewRadiusLarge, BrewRadiusLarge, BrewRadiusSmall, BrewRadiusLarge)
        }
    } else {
        RoundedCornerShape(BrewRadiusLarge, BrewRadiusLarge, BrewRadiusLarge, BrewRadiusSmall)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(modifier = Modifier.widthIn(max = 300.dp)) {
            // AI 过程卡片：放在气泡**上方**、气泡之外 —— 它描述的是"回答是怎么来的"，
            // 混进气泡正文里会和回答本身抢注意力（且气泡内嵌套卡片视觉上是双层容器）。
            //
            // ★ 2026-10-12：`update_plan` 步骤**不进时间线** —— 计划入口已移到输入框上方那一行
            //   （ChatScreen 的 [PlanChip] + [PlanSheet]），这里剔掉它，避免同一条计划出现两份、
            //   也避免「计划步骤」在"过程 · N 步"里被当成一次工具调用计数。
            val traceSteps = if (isUser) emptyList() else msg.trace.filterNot { it.kind == AgentStep.Kind.PLAN }
            // ★ C1 计划进度置顶（2026-12-08）：计划步骤仍不进时间线（完整清单在输入框上方
            //   的 PlanChip/PlanSheet），但这里单独取出来喂过程卡顶部的进度条 —— 用户在看
            //   "AI 做了什么"时第一眼要看到"任务做到第几步了"（v0 "Task 1 of 7" 的预期感）。
            //   取**最后一条** PLAN：同 key 覆盖让一条消息里的计划更新只留终态，但历史消息
            //   可能有多条不同 key 的计划步骤，取最新那条才与底栏 latestPlanStep 口径一致。
            val planStep = if (isUser) null else msg.trace.lastOrNull { it.kind == AgentStep.Kind.PLAN }
            if (traceSteps.isNotEmpty() || planStep != null) {
                TraceBlock(
                    msg.id, traceSteps, msg.usage, expandTrace,
                    planStep = planStep, failed = msg.failed,
                    onRetryStep = onRetryStep, retryingKey = retryingKey,
                )
                Spacer(Modifier.height(6.dp))
            }
            // 工具执行阶段正文还是空的：此时只显示过程卡片，等正文开始流式生成再出现气泡，
            // 避免留下一个「只有时间戳的空气泡」。
            // （本轮过程里只有计划步骤时两条都不渲染 —— 那条计划已经在上方入口里可见，
            //   此时再补一个空气泡反而多一块空白。）
            val showBubble = msg.content.isNotBlank() || msg.imageUrl != null ||
                msg.filePath != null || msg.trace.isEmpty()
            if (showBubble) {
                // 用户气泡整体可点 = 编辑重发。只挂**单击**（长按仍归 SelectionContainer 的选字）；
                // clickable 放在 background 之后、padding 之前：水波纹被裁在圆角内，且整个内边距都可点。
                // nerv 排版：用户气泡底板换深色 plate（原 BrewChat 底会把左色条吃掉），
                // drawBehind 在背景之上画左侧 2px 强调色条（clip 在直角 shape 内）
                val bubbleModifier = Modifier
                    .clip(bubbleShape)
                    .background(if (nervUser) BrewPanel else if (isUser) BrewChat else BrewPanelAlt)
                    .let { m ->
                        if (nervUser) {
                            m.drawBehind {
                                drawRect(
                                    color = BrewChat,
                                    topLeft = Offset.Zero,
                                    size = Size(2.dp.toPx(), size.height),
                                )
                            }
                        } else {
                            m
                        }
                    }
                    .let { m -> if (isUser && onClickUser != null) m.clickable { onClickUser?.invoke() } else m }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                Column(modifier = bubbleModifier) {
                    // ★ 图片与文件**可以同时挂**在同一条消息上（2026-10-12 审计修）：原先用
                    //   `imageUrl?.let{…} ?: filePath?.let{…}` 串联 ⇒ 有图时文件卡被整个吞掉
                    //   （用户上传「图片 + 说明文件」时文件凭空消失）。改为各自独立渲染，caption 只出一次。
                    val hasAttachment = msg.imageUrl != null || msg.filePath != null
                    // 图片消息：先渲染图片卡片（仅手机端；眼镜端 TTS/显示不受影响）
                    msg.imageUrl?.let { url ->
                        ChatImageCard(
                            url = url,
                            // HUD 预览卡的「关闭」= 摘掉手机端预览 + 同时收起眼镜端 HUD
                            // （2026-10-25 用户要求）。hideHud 幂等：眼镜没在显示也无害。
                            onClose = if (url.startsWith("hud://")) {
                                {
                                    ChatStateHolder.dismissHudPreview(msg.id)
                                    previewCloseScope.launch(Dispatchers.IO) {
                                        GlassHudToolProvider.hideHud(ctx)
                                    }
                                }
                            } else {
                                null
                            },
                        )
                    }
                    // 文件消息（用户上传 / AI 产出）：文件卡，形态与图片一致
                    msg.filePath?.let { path ->
                        ChatFileCard(
                            path = path,
                            name = msg.fileName ?: path.substringAfterLast('/'),
                            chars = msg.fileChars,
                        )
                    }
                    if (msg.content.isNotBlank()) {
                        // caption 一律走 markdown（2026-10-06 审计修）：caption 由模型自由填写，
                        // 常写成「这是 **架构图**：\n- 第一层」这种带格式的内容，用 Text 会把
                        // 星号/连字符**原样显示**；「先流正文、再挂附件」时纯文本还会让整条回复掉格式。
                        ChatMarkdownBody(
                            text = msg.content,
                            textColor = if (isUser && !nerv) BrewBg else BrewTextBright,
                            nerv = nerv,
                            modifier = if (hasAttachment) Modifier.padding(top = 6.dp) else Modifier,
                        )
                    }
                    // 失败提示条的内联重试（专业 Agent 标配）：一 tap 重问，不用进菜单找
                    if (msg.failed && onRetry != null) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(BrewRadiusSmall))
                                .border(1.dp, BrewRed.copy(alpha = 0.45f), RoundedCornerShape(BrewRadiusSmall))
                                .clickable {
                                    hapticTick()
                                    onRetry()
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                tint = BrewRed,
                                modifier = Modifier.size(13.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = stringResource(R.string.chat_msg_retry),
                                color = BrewRed,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                    // 第十二批：插件「回合尾巴」seat（官方 conversation.chat.turnTail，
                    // 语义 = 一轮完成后、标准动作行之前的特性条目）。空座/非最新轮 = 零高。
                    if (!isUser) ChatTurnTailSeat(isLatestTurn)
                    // ★ Token 成本的**兜底出口**（2026-10-06 审计修）：
                    // [TraceCostLine] 原本只在过程卡 `if (expanded)` 分支里，而**纯闲聊消息
                    // 的 `trace` 为空 ⇒ 过程卡根本不渲染** ⇒ 那条消息的 usage 落盘了却
                    // 在UI 上没有任何出口（用户问一句"你好"，服务端回了 usage，看不到）。
                    // 这里在气泡内补一行，只有"过程卡不存在"时才显示，避免与卡内那份重复。
                    if (msg.trace.isEmpty() && msg.usage != null) {
                        InlineCostText(msg.usage)
                    }
                    Row(
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = msg.time,
                            color = if (isUser && !nerv) BrewBg.copy(alpha = 0.7f) else BrewMuted,
                            fontSize = 10.sp,
                        )
                        // P1-8：半截标记只出现在 AI 消息的时间旁，弱色轻量，不与过程卡重复
                        if (partial && !isUser) {
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.trace_partial_suffix),
                                color = BrewDim,
                                fontSize = 10.sp,
                            )
                        }
                        if (onActions != null) {
                            Spacer(Modifier.width(2.dp))
                            // 操作入口做成「···」而不是长按：气泡正文包在 SelectionContainer 里，
                            // 长按会被「选择文字」消费掉 —— 用户根本摸不到菜单（真机验证的结论）。
                            Icon(
                                imageVector = Icons.Filled.MoreHoriz,
                                contentDescription = stringResource(R.string.chat_msg_actions),
                                tint = if (isUser && !nerv) BrewBg.copy(alpha = 0.85f) else BrewMuted,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clickable {
                                        hapticTick()
                                        onActions()
                                    },
                            )
                        }
                        // 播放按钮（仅 AI 回复）：点一下用当前音色播报本条内容。
                        // 云萌音色 = 手机出声；默认音色 = 眼镜端离线 TTS。再点一次 = 停止。
                        if (!isUser && onSpeak != null) {
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = stringResource(R.string.chat_speaker_play),
                                tint = if (speaking) BrewChat else BrewMuted,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clickable {
                                        hapticTick()
                                        onSpeak()
                                    },
                            )
                        }
                    }
                }
            }
            // 重新生成版本翻页器（P2b，对标 ChatGPT ‹N/N›）：挂在气泡正下方、
            // 不进气泡 —— 它不属于任何一版回答的内容，是"这一轮有 N 版"的元信息。
            // 放在气泡 Column 内而不是 Row 外：与气泡左对齐（右对齐的是用户气泡，不适用）。
            if (!isUser && msg.versions.isNotEmpty() && onSwitchVersion != null) {
                Spacer(Modifier.height(3.dp))
                VersionPager(
                    selected = msg.versionIndex,
                    total = msg.versions.size + 1,
                    onSelect = onSwitchVersion,
                )
            }
        }
    }
}

/** 过程卡片展开时最多显示的步骤数：超出只留最近几步，避免长任务把对话列表撑成瀑布 */
private const val MAX_VISIBLE_STEPS = 6

/**
 * 版本翻页器（P2b）：‹ 2/3 ›。selected ∈ 0..total-1，两端箭头各自禁用。
 * 位置数字是唯一常显文本（位置本身就是语义）；箭头带无障碍描述，弱色禁用态。
 */
@Composable
private fun VersionPager(selected: Int, total: Int, onSelect: (Int) -> Unit) {
    val canPrev = selected > 0
    val canNext = selected < total - 1
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Filled.ChevronLeft,
            contentDescription = stringResource(R.string.chat_version_prev),
            tint = if (canPrev) BrewMuted else BrewDim.copy(alpha = 0.4f),
            modifier = Modifier
                .size(16.dp)
                .clickable(enabled = canPrev) { onSelect(selected - 1) },
        )
        Text(
            text = "${selected + 1}/$total",
            color = BrewMuted,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = stringResource(R.string.chat_version_next),
            tint = if (canNext) BrewMuted else BrewDim.copy(alpha = 0.4f),
            modifier = Modifier
                .size(16.dp)
                .clickable(enabled = canNext) { onSelect(selected + 1) },
        )
    }
}

/**
 * AI 过程区块（思考 / 工具调用时间线 + 本轮成本）。
 *
 * 默认展开：用户提问的正是"到底调了什么工具"，默认收起等于没解决。可点击标题折叠。
 *
 * 展开状态分**两层**，各管各的（这正是"设置页开关"与"卡片箭头"不再打架的机制）：
 *  - **默认层** `expandByDefault`（设置页「展开过程」）：每帧实时读，改了就跟着变；
 *  - **手动层** `hasManual`/`manualOpen`（用户在这张卡上点过箭头）：动过即优先，覆盖默认层。
 *  ⇒ 改设置页时**没手动动过的卡片**会一起变；他单独折过的那张保持原样，不会被弹开。
 *
 * @param msgId 用作 remember 的 key：不同消息各自记住自己的**手动**操作
 * @param steps 该轮全部过程步骤（按发生顺序；同 key 的更新已在 [com.rokidlab.phone.store.ChatStateHolder.upsertTrace] 覆盖合并）
 * @param usage 本轮 token 成本；**展开时**在区块右下角显示（收起时只有一行标题，塞进去会把标题挤乱）
 * @param expandByDefault **默认**展开状态（来自设置页「展开过程」）。
 *   ⚠️ 它**不是"初始值快照"**：快照会让用户在设置里改完之后聊天窗口毫无反应 ——
 *   设置页说"展开"、卡片还是折着，两个控件各说各的（用户报的冲突）。
 */
@Composable
private fun TraceBlock(
    msgId: Long,
    steps: List<AgentStep>,
    usage: MsgUsage?,
    expandByDefault: Boolean,
    /** C1：本轮的计划步骤（`Kind.PLAN`）；null = 本轮没有计划，进度条不出现 */
    planStep: AgentStep? = null,
    failed: Boolean = false,
    /** C2：失败步骤重试回调 / 正在重试的 key（见 ChatBubble 同名字段注释） */
    onRetryStep: ((AgentStep) -> Unit)? = null,
    retryingKey: String? = null,
) {
    // 没单独动过这张卡 ⇒ 跟随设置页默认值；动过 ⇒ 以用户点的为准
    // ★ 审计修 2026-10-26：remember(msgId) 在 LazyColumn 回收组合后丢失（滚出屏幕再滚回来
    //   折叠状态被重置）。改 rememberSaveable；Boolean? 不满足 rememberSaveable 的 T:Any
    //   约束，拆成 hasManual（是否手动动过）+ manualOpen（手动后的开/关）两个可保存标志。
    var hasManual by rememberSaveable(msgId) { mutableStateOf(false) }
    var manualOpen by rememberSaveable(msgId) { mutableStateOf(false) }
    // 完成后的"自动折叠"曾直接写 hasManual=true —— 它把这张卡永久踢出默认值管辖，
    // 于是设置页开着「展开过程」也不生效（用户 2026-11-29 实机反馈）。
    // 改成独立标志：只作为「设置页=收起」时的补充，设置页=展开时绝不压着卡片。
    var autoCollapsed by rememberSaveable(msgId) { mutableStateOf(false) }
    val expanded = if (hasManual) manualOpen else if (autoCollapsed) false else expandByDefault
    // 是否已点开"看全部步骤"（默认只显示"最近若干步 + 文件操作"，见 [visibleTraceSteps]）
    var showAll by rememberSaveable(msgId) { mutableStateOf(false) }
    // AWAITING_CONFIRM 也算"进行中" —— 它同样在等一个外部回应（用户点头），
    // 若不算，卡片会提前收起那颗转圈点，用户反而看不到"正在等你确认"。
    val running = steps.any {
        it.state == AgentStep.State.RUNNING || it.state == AgentStep.State.AWAITING_CONFIRM
    }
    // ★ 三层拆分（2026-12-08 B 期）：主视图只留**动作**，框架自我调节（重试/降载/预算/
    //   授权留痕）与成本收进「详情」抽屉。大厂（Claude Code 的 Ctrl+O、Codex）都这么分层：
    //   动作是新闻、机制是历史 —— 混在一起就不是"过程"而是"日志"（用户原话："乱七八糟"）。
    //   计数口径用**行**而不是步：30 次内层调用折叠成 1 行摘要后，"4 个动作"才是用户
    //   真正看到的东西（"30 步"只会让人以为界面坏了）。
    val rows = traceRows(visibleTraceSteps(steps, showAll), showAll = showAll)
    val mainRows = rows.filterNot { it.isDetailOnly() }
    val failedRows = mainRows.count { it.hasFailure() }
    // DSH Go 借鉴（2026-11-22）：任务做完后中间过程**自动折叠成一行** —— running 由 true 转
    // false（本轮收尾）且用户没手动动过这张卡时收起，长对话不被工具调用刷屏。
    // 摘要行始终在（"过程 · N 步"），想回看点开即可；wasRunning 用普通 remember 足够 ——
    // 组合销毁重建（滚出屏）后无需补触发，收起状态已落在 hasManual/manualOpen 里。
    var wasRunning by remember(msgId) { mutableStateOf(false) }
    LaunchedEffect(running) {
        // 只在设置页明确选择「收起」时才做完成自动折叠；「展开」必须一路展开到底。
        if (wasRunning && !running && !hasManual && !expandByDefault) {
            autoCollapsed = true
        }
        wasRunning = running
    }
    // 设置页从「收起」改回「展开」时，先前自动折叠的残留不能继续生效。
    LaunchedEffect(expandByDefault) {
        if (expandByDefault) autoCollapsed = false
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // ⚠️ 保持 10dp（**不要**改成刻度里的 8/12）：全项目 11 个文件都拿 10dp 当"卡片圆角"
            // （文件卡/图片卡/媒体卡/表格卡/代码卡/各对话框），过程卡也是卡片，
            // 单独"合规"会让它跟所有兄弟卡片不一致 —— 这才是更严重的不一致。
            // 真正的问题在规范侧：UI-DESIGN.md 的刻度（4/8/12/16/20）里**没有 10**，
            // 而实现里 10dp 是事实标准 ⇒ 要么把它补进刻度，要么全站统一迁移，
            // 属于独立一轮的事，别在改单个组件时顺手"修正"。
            .clip(RoundedCornerShape(10.dp))
            .background(BrewPanel)
            .border(1.dp, BrewBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
            // 展开/收起平滑过渡（瞬变会让"过程"卡一惊一乍；时长与气泡入场一致）
            .animateContentSize(tween(durationMillis = 220, easing = FastOutSlowInEasing)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    hasManual = true
                    manualOpen = !expanded
                    autoCollapsed = false
                },
        ) {
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = stringResource(
                    if (expanded) R.string.chat_trace_collapse else R.string.chat_trace_expand
                ),
                tint = BrewMuted,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.chat_trace_title),
                color = BrewMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.chat_trace_actions, mainRows.size),
                color = BrewDim,
                fontSize = 11.sp,
            )
            // ★ 实时 token 计量（2026-10-12 对标 Codex）：生成中显示本轮已计费累计
            //   （`≈1.2k tokens`）。与最终 [TraceCostLine] 的关系：这是**进行中**的
            //   下界估计（标 ≈），收尾后由成本行给出权威数字。仅 running 时显示。
            // ★ 2e（2026-12-01）：有总闸值时升级为「≈N / cap」—— 没有刻度的数字
            //   不是进度条；cap=0（窗口未知不限）回退纯数字。
            if (running) {
                ChatStateHolder.liveTokens.collectAsState().value?.takeIf { it > 0 }?.let { live ->
                    val cap = ChatStateHolder.liveTokenCap.collectAsState().value
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (cap != null && cap > 0) {
                            stringResource(
                                R.string.chat_trace_live_tokens_capped,
                                "≈" + fmtTokens(live), fmtTokens(cap),
                            )
                        } else {
                            stringResource(R.string.chat_trace_live_tokens, "≈" + fmtTokens(live))
                        },
                        color = BrewDim,
                        fontSize = 11.sp,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            // 本轮**真实墙钟**（2026-12-08）：收起/展开都在标题行右端给一个总时长 ——
            // 每一步的 durationMs 只说明"那一步多久"，用户要的是"这轮到底花了多久"。
            // 取 usage.elapsedMs（服务端与本机共同结算），拿不到就不显示，不编数字。
            usage?.elapsedMs?.takeIf { it > 0 }?.let {
                Text(text = fmtElapsed(it), color = BrewDim, fontSize = 11.sp)
                Spacer(Modifier.width(6.dp))
            }
            if (running) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = BrewAmber,
                )
            } else if (failedRows > 0) {
                // 有失败**步骤**时给具体条数（2026-12-08）：只说"失败"用户得展开翻
                // 才知道是哪个动作挂了；`1 失败` 与行内红色行一一对应得上。
                Text(
                    text = stringResource(R.string.chat_trace_failed_count, failedRows),
                    color = BrewRed,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            } else if (failed) {
                // DSH Go 摘要行借鉴（2026-11-22）：收起状态也要能看出这轮失败了，
                // 不用展开翻步骤才知道 —— 红字「失败」常驻摘要行。
                Text(
                    text = stringResource(R.string.chat_trace_failed),
                    color = BrewRed,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        // ★ C1 计划进度条（2026-12-08）：**收起/展开都常驻**在标题行下方 —— 它回答的是
        //   "任务做到第几步了"，是先看预期再看的动作（v0 "Task 1 of 7"）。不塞进详情抽屉，
        //   因为进度是**当下状态**不是历史机制；也不跟折叠态叙事行合并 —— 那个回答"此刻在干嘛"。
        //   数据取自 planStep.planSteps（update_plan 的结构化产物），不另造第二份。
        if (planStep != null && planStep.planSteps.isNotEmpty()) {
            PlanProgressLine(planStep)
        }
        // ★ 折叠态叙事行（2026-12-08 对标 ChatGPT Deep Research / Claude Code 的
        //   Progress Ledger 模式）：收起且还在跑时，标题行下补一行"它此刻在干嘛"。
        //   旧行为收起态只有转圈 + token 数 —— 用户分不出"在干活"和"卡死了"；
        //   大厂的共识是收起状态永远显示**当前子任务**的一句话（状态行即进度叙事）。
        //   文案 = stepText（正在思考 / 当前时间 / 等你确认）+ detail（此刻具体内容：
        //   思考步骤经 compactTail 后正是**最新推理尾巴**，折叠行因此自带 ticker）。
        //   展开时不显示 —— 步骤明细就在下面，再来一行是重复。
        if (!expanded && running) {
            steps.lastOrNull {
                it.state == AgentStep.State.RUNNING || it.state == AgentStep.State.AWAITING_CONFIRM
            }?.let { current ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    // 缩进对齐标题文字（箭头 16dp + 间距 4dp）
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .padding(start = 20.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(BrewAmber),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = currentNarrativeText(current),
                        color = BrewMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        if (expanded) {
            val shown = visibleTraceSteps(steps, showAll)
            val folded = steps.size - shown.size
            // ★ 被折叠的步骤必须有**出口**（2026-10-10 用户反馈："折叠的过程现在不能再展开"）：
            //   只写一行"另有 N 步已折叠"却不给点击入口，等于把过程的一部分永久藏起来 ——
            //   而用户想查"它到底做了什么"时，缺的往往正是那几步。
            if (folded > 0 || (showAll && steps.size > MAX_VISIBLE_STEPS)) {
                // 缩进到与步骤正文同列、且**不再加第二个箭头**：卡片标题已经有一枚箭头，
                // 同一列里并排两枚箭头（一枚管整卡、一枚管折叠步骤）用户分不清谁管谁。
                // 可点性改用颜色表达 —— 与产物芯片的链接色同一套（BrewChat）。
                Text(
                    text = if (folded > 0) {
                        stringResource(R.string.chat_trace_more, folded)
                    } else {
                        stringResource(R.string.chat_trace_less)
                    },
                    color = BrewChat,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .clip(RoundedCornerShape(BrewRadiusSmall))
                        .clickable { showAll = !showAll }
                        .padding(start = 22.dp, top = 2.dp, bottom = 2.dp),
                )
            }
            mainRows.forEach { row ->
                when (row) {
                    // 计划步骤在 [ChatBubble] 里已被剔除（入口在输入框上方），这里只是 when 穷尽
                    is TraceRow.Single -> when {
                        row.step.kind == AgentStep.Kind.PLAN -> Unit
                        // ★ 命令类工具走专用命令卡（shell 图标 + monospace 命令 + 状态徽标 + 可展开输出），
                        //   判据是 command 非空 —— 旧历史（本字段落地前）为 null ⇒ 自动退回通用行。
                        row.step.command != null -> CommandStepCard(row.step)
                        else -> TraceStepRow(
                            row.step,
                            onRetry = if (onRetryStep != null && FailedStepRetry.isRetryable(row.step)) {
                                { onRetryStep(row.step) }
                            } else null,
                            retrying = retryingKey == row.step.key,
                        )
                    }
                    // 折叠的只读/命令组：一行摘要，点开看明细
                    is TraceRow.Group -> TraceGroupRow(row.items)
                }
            }
            // ★ 详情抽屉（2026-12-08 B 期）：框架自我调节 + 成本行的唯一出口。
            //   主视图不再直接铺成本行 —— 它是最宽最显眼的一行，会把"过程"读成"账单"。
            TraceDetailSection(msgId, steps, usage)
        }
    }
}

/**
 * 计划进度条（C1，2026-12-08）：过程卡标题行下方常驻的一行 —— `3/5 已做` + 分段进度。
 *
 * ## 为什么要它
 * 大厂共识（v0 "Task 1 of 7" / ChatGPT Deep Research 的 checklist）：先给用户"做到哪了"
 * 的预期，再给动作明细。收起态尤其需要 —— 用户从聊天列表扫过去，一行进度就能判断
 * "快做完了"还是"才刚开始"，比转圈动画有效。
 *
 * ## 数据源唯一
 * 只读 [AgentStep.planSteps]（update_plan 的结构化产物），与输入框上方的 [PlanSheet] 同源。
 * 这里**不**显示步骤标题（那是完整清单的职责，重复会撑爆收起态卡片）—— 只给计数 +
 * 分段条；想看全清单点底栏的计划图标。
 */
@Composable
private fun PlanProgressLine(step: AgentStep) {
    val steps = step.planSteps
    if (steps.isEmpty()) return
    val done = steps.count { it.status == "done" }
    val live = isPlanLive(step)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, start = 20.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.Checklist,
            contentDescription = null,
            tint = if (done == steps.size) BrewSuccess else BrewDim,
            modifier = Modifier.size(12.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.chat_trace_plan_progress, done, steps.size),
            color = if (done == steps.size) BrewSuccess else BrewMuted,
            fontSize = 11.sp,
            maxLines = 1,
        )
        Spacer(Modifier.width(8.dp))
        // 分段条：一步一段（2~6 段，不会撑开）；done 实心 / 进行中琥珀 / 待做弱色。
        // 用 weight 等分而非固定宽度 —— 不同步数下都刚好填满剩余空间。
        steps.forEach { ps ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(3.dp)
                    .clip(RoundedCornerShape(BrewRadiusSmall))
                    .background(
                        when {
                            ps.status == "done" -> BrewSuccess
                            ps.status == "in_progress" && live -> BrewAmber
                            else -> BrewBorder
                        },
                    ),
            )
            Spacer(Modifier.width(2.dp))
        }
    }
}

/**
 * 折叠组行：一行摘要 + 可点开明细（2026-12-08 B 期）。
 *
 * ## 为什么要折叠，而不是全铺开
 * PTC 程序内一轮可能有几十次只读/命令调用。它们**单条都没有决策价值**
 * （"读了 a.kt"、"读了 b.kt"…），但有两条信息值得留：**做了多少**（进度感）
 * 和**能点开核对**（信任）。Claude Code 的 `Ran 3 tools: Bash ×2, Read` 就是这个折中：
 * 主视图一行，`Ctrl+O` 看明细。
 *
 * ⚠️ 写文件 / 失败 / 取消的调用**不进这个组**（见 [groupRunSubs]）：
 * 前者要带产物芯片和「恢复」入口，后者要留红色的可重试行 —— 都不能被摘要吞掉。
 */
@Composable
private fun TraceGroupRow(items: List<AgentStep>) {
    // 组内第一条的 key 稳定（`ptc:<父>:<子>`），用作展开状态的身份
    var open by rememberSaveable(items.firstOrNull()?.key ?: "trace-group") { mutableStateOf(false) }
    val anyRunning = items.any {
        it.state == AgentStep.State.RUNNING || it.state == AgentStep.State.AWAITING_CONFIRM
    }
    val totalMs = items.sumOf { it.durationMs ?: 0L }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(BrewRadiusSmall))
                .clickable { open = !open }
                .padding(top = 3.dp, bottom = 3.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(if (anyRunning) BrewAmber else BrewDim),
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = stringResource(
                    if (open) R.string.chat_trace_collapse else R.string.chat_trace_expand
                ),
                tint = BrewDim,
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(2.dp))
            Text(
                text = groupSummaryText(items),
                color = BrewMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (totalMs > 0) {
                Spacer(Modifier.width(6.dp))
                Text(text = fmtElapsed(totalMs), color = BrewDim, fontSize = 10.sp)
            }
        }
        if (open) {
            Column(modifier = Modifier.padding(start = 12.dp)) {
                items.forEach { s ->
                    if (s.command != null) CommandStepCard(s) else TraceStepRow(s)
                }
            }
        }
    }
}

/**
 * 折叠组的摘要文案（"读了 7 个文件 · 跑了 6 条命令"）。
 *
 * 读取按**去重后的文件数**算，不按调用次数 —— 同一个文件被读三遍，用户关心的是
 * "它翻了几个文件"，不是"它读了几次"。命令按条数（每条命令都是独立动作）。
 * 两类都没有时如实说"其他 N 步"，不编一个漂亮的说法。
 */
@Composable
private fun groupSummaryText(items: List<AgentStep>): String {
    val readFiles = items
        .flatMap { s -> s.artifacts.filter { it.action == AgentStep.Action.READ }.map { it.path } }
        .distinct()
    val readSteps = items.count { s -> s.artifacts.any { it.action == AgentStep.Action.READ } }
    val commandCount = items.count { it.command != null }
    val otherCount = items.size - readSteps - commandCount
    val parts = ArrayList<String>(3)
    if (readFiles.isNotEmpty()) {
        parts.add(stringResource(R.string.chat_trace_group_reads, readFiles.size))
    } else if (readSteps > 0) {
        parts.add(stringResource(R.string.chat_trace_group_reads_no_path, readSteps))
    }
    if (commandCount > 0) {
        parts.add(stringResource(R.string.chat_trace_group_commands, commandCount))
    }
    if (otherCount > 0) {
        parts.add(stringResource(R.string.chat_trace_group_others, otherCount))
    }
    return if (parts.isEmpty()) {
        stringResource(R.string.chat_trace_group_others, items.size)
    } else {
        parts.joinToString(" · ")
    }
}

/**
 * 「详情」抽屉（2026-12-08 B 期）。
 *
 * ## 收什么
 * [AgentStep.Kind.FRAMEWORK] 的**已完成**步骤（授权留痕"已获你确认：run_shell"、
 * 路由降载、预算追加、重试记录）+ 本轮的 token 成本行。
 *
 * ## 为什么这些不该在主视图（用户 2026-12-08 实测："框架处理、已获你确认这些我看不懂"）
 * 它们是**框架对自己做的事**，不是 AI 对用户的事。Claude Code 把等价内容放在 `Ctrl+O`
 * 的记录视图里；主视图只留"读了什么、改了什么、跑到哪一步"。
 * 但**不能删** —— 排查"为什么它擅自执行了 shell"时必须能查到那一次授权，
 * 所以给一个默认收起的抽屉，而不是丢掉。
 *
 * ⚠️ 进行中的框架步骤（正在重试）**不进这里**，由 [TraceRow.isDetailOnly] 留在主视图 ——
 * 那时它是"新闻"不是"历史"。
 */
@Composable
private fun TraceDetailSection(msgId: Long, steps: List<AgentStep>, usage: MsgUsage?) {
    val fw = steps.filter {
        it.kind == AgentStep.Kind.FRAMEWORK &&
            it.state != AgentStep.State.RUNNING &&
            it.state != AgentStep.State.AWAITING_CONFIRM
    }
    // 没有框架记录、也没有用量 ⇒ 整个抽屉不出现（不给"点开是空的"的假入口）
    if (fw.isEmpty() && usage == null) return
    var open by rememberSaveable(msgId) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .clip(RoundedCornerShape(BrewRadiusSmall))
                .clickable { open = !open }
                .padding(vertical = 2.dp),
        ) {
            Icon(
                imageVector = if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = stringResource(
                    if (open) R.string.chat_trace_collapse else R.string.chat_trace_expand
                ),
                tint = BrewDim,
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(2.dp))
            Text(
                text = stringResource(R.string.chat_trace_detail),
                color = BrewDim,
                fontSize = 10.sp,
            )
            if (fw.isNotEmpty()) {
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.chat_trace_detail_hidden, fw.size),
                    color = BrewDim,
                    fontSize = 10.sp,
                )
            }
        }
        if (open) {
            Column(modifier = Modifier.padding(start = 14.dp, top = 2.dp)) {
                fw.forEach { s ->
                    Text(
                        text = s.detail,
                        color = BrewDim,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }
                TraceCostLine(usage)
            }
        }
    }
}

/**
 * 过程卡片展开时渲染哪些步骤。
 *
 * ## 为什么不是简单取「最近 N 步」（2026-10-10 用户反馈）
 * 文件操作（新建 / 修改 / 删除，即带 [AgentStep.artifacts] 的步骤）是用户最关心的
 * "它到底动了什么"，但它们通常集中在一轮的**前段**；收尾阶段的命令 / 思考会把它们挤出
 * `takeLast(N)` 的窗口 —— 用户看到的最后 6 步全在跑命令，文件操作凭空消失
 *（用户原话："文件操作的过程看不到了"）。
 * ⇒ **文件操作步骤恒可见**，其余步骤只保留最近 [MAX_VISIBLE_STEPS] 条，
 *   合并后仍按原始时间顺序（不重排，过程必须读得出先后）。
 *
 * @return 可见步骤（保持发生顺序）；被略过的条数由调用方按「总步数 − 可见数」如实显示
 * @param showAll 用户已点开"看全部"⇒ 原样返回，交给对面那行折叠入口去收起
 */
internal fun visibleTraceSteps(steps: List<AgentStep>, showAll: Boolean = false): List<AgentStep> {
    if (showAll || steps.size <= MAX_VISIBLE_STEPS) return steps
    val keepFrom = steps.size - MAX_VISIBLE_STEPS
    return steps.filterIndexed { i, step -> i >= keepFrom || step.artifacts.isNotEmpty() }
}

// ═══════════ 过程卡「渲染行」（2026-12-08 三层拆分 B 期）═══════════

/**
 * 过程卡里的一**渲染行**。
 *
 * ## 为什么要在「步骤」之外再造一层「行」
 * PTC 架构下模型一轮只直调 `run_code`，真实工作全在程序内嵌套发生 —— 一轮 30 次调用
 * 就是 30 条 [AgentStep]。若一条一步地铺开，过程卡会变成 30 行日志，用户根本读不完
 * （2026-12-08 真机："这个过程看上去乱七八糟"）。但**只按最近 N 条截断**也不对：
 * 被截掉的往往是"改了哪个文件"，那正是用户最想看的（[visibleTraceSteps] 的教训）。
 *
 * ⇒ 引入「行」：**有意义的动作各自成行**（写文件、失败），**连读的只读/命令折叠成一行
 * 摘要**（"读了 7 个文件 · 跑了 6 条命令"）—— 这正是 Claude Code 的折叠纪律
 * （`Ran 3 tools: Bash ×2, Read`），也是它被评价为"读起来像 changelog"的原因。
 */
internal sealed class TraceRow {
    abstract val steps: List<AgentStep>

    /** 一行一步：动作、思考、或未被折叠的内层调用 */
    class Single(val step: AgentStep) : TraceRow() {
        override val steps: List<AgentStep> get() = listOf(step)
    }

    /** 折叠成一行摘要的一组内层调用（点开看明细） */
    class Group(val items: List<AgentStep>) : TraceRow() {
        override val steps: List<AgentStep> get() = items
    }
}

/** 写型动作：产物落在磁盘上、能被「恢复」找回 ⇒ 值得独占一行 */
internal val WRITE_LIKE_ACTIONS = setOf(
    AgentStep.Action.WRITE,
    AgentStep.Action.CREATE,
    AgentStep.Action.DELETE,
    AgentStep.Action.MOVE,
)

/** run_code 的外层工具名（PTC 唯一具名工具） */
private const val RUN_CODE_TOOL_NAME = com.rokidlab.phone.ai.ptc.PtcRunCode.RUN_CODE_NAME

/**
 * 该行是否只属于「详情」（框架自我调节：重试 / 降载 / 预算追加 / 授权留痕）。
 *
 * ## 判据为什么带 state
 * 已完成的框架行为是**历史**（"重试过 2 次"），收进详情才不会把主视图灌满；
 * 但**进行中**的框架行为是**新闻**（"正在第 2 次重试"）—— 那时主视图只剩一个转圈点，
 * 藏起来用户就不知道它在等什么。⇒ RUNNING/AWAITING_CONFIRM 一律留在主视图。
 */
internal fun TraceRow.isDetailOnly(): Boolean =
    steps.isNotEmpty() && steps.all { s ->
        s.kind == AgentStep.Kind.FRAMEWORK &&
            s.state != AgentStep.State.RUNNING &&
            s.state != AgentStep.State.AWAITING_CONFIRM
    }

/** 该行是否含失败步骤（摘要行的"N 失败"用它，不用消息级的 failed 标志） */
internal fun TraceRow.hasFailure(): Boolean =
    steps.any { it.state == AgentStep.State.FAILED }

/**
 * 步骤 → 渲染行（纯函数，可 JVM 单测）。
 *
 * 三条规则：
 * 1. **连续同父的内层调用**（`ptc:<外层>:<内层>` 且父 id 相同）归为一组，组内再按
 *    [groupRunSubs] 把只读/命令折叠成摘要行 —— 有写产物或失败的仍各自成行。
 * 2. **外层 run_code 行**只在"程序本身"失败/取消时保留：JS 语法错误、超时这类信息
 *    子行讲不出来；正常结束则不再显示「运行程序」—— 它只是承载这些调用的容器，
 *    留着就是那个让用户觉得"乱"的黑盒（30 次调用说成一条 204ms）。
 * 3. 其余步骤原样一行一步。
 *
 * @param showAll 用户已点开"看全部" ⇒ 不做组内折叠，逐个显示（逃生口）
 */
internal fun traceRows(steps: List<AgentStep>, showAll: Boolean = false): List<TraceRow> {
    // ★「这个父调用到底派发过子调用吗」用**全表**判断，不看相邻位置：
    //   父行与第一条子行之间可能插进框架步骤（授权留痕 / 代码生成进度 / 计划更新），
    //   按 `steps[i + 1]` 判相邻会让这些轮次的黑盒重新冒出来 —— 而且只在这些轮次冒，
    //   是最难复现的那类 bug。全表判断与位置无关，插多少条都不影响。
    val parentsWithChildren = steps.mapNotNullTo(HashSet(steps.size)) {
        AgentStep.runSubParentOf(it.key)
    }
    val out = ArrayList<TraceRow>(steps.size)
    var i = 0
    while (i < steps.size) {
        val s = steps[i]
        val parent = AgentStep.runSubParentOf(s.key)
        if (parent != null) {
            // 连续同父内层行（顺序即派发顺序，同线程串行产生）
            val subs = ArrayList<AgentStep>(4)
            var j = i
            while (j < steps.size && AgentStep.runSubParentOf(steps[j].key) == parent) {
                subs.add(steps[j])
                j++
            }
            if (showAll) subs.forEach { out.add(TraceRow.Single(it)) } else out.addAll(groupRunSubs(subs))
            i = j
            continue
        }
        val outerCallId = runCodeCallIdOf(s)
        if (outerCallId != null && outerCallId in parentsWithChildren) {
            if (s.state == AgentStep.State.FAILED || s.state == AgentStep.State.CANCELLED) {
                out.add(TraceRow.Single(s))
            }
            i++
            continue
        }
        out.add(TraceRow.Single(s))
        i++
    }
    return out
}

/** run_code 外层行的 callId（从覆盖键 `tool:<callId>` 反解）；不是则 null */
private fun runCodeCallIdOf(step: AgentStep): String? =
    if (step.kind == AgentStep.Kind.TOOL &&
        step.title == RUN_CODE_TOOL_NAME &&
        step.key.startsWith("tool:")
    ) {
        step.key.removePrefix("tool:")
    } else {
        null
    }

/**
 * 一组内层调用 → 行：有写产物 / 失败 / 取消的各自成行，其余折叠成**一个**摘要行。
 *
 * 摘要行插在「第一个被折叠项」的位置，保持时间顺序可读（不把噪音统一挪到末尾）。
 */
internal fun groupRunSubs(subs: List<AgentStep>): List<TraceRow> {
    fun isOwnRow(s: AgentStep): Boolean =
        s.state == AgentStep.State.FAILED ||
            s.state == AgentStep.State.CANCELLED ||
            s.artifacts.any { it.action in WRITE_LIKE_ACTIONS }

    val noise = subs.filterNot { isOwnRow(it) }
    // ★ 只有 0~1 项要折叠时**没有"折叠"可言**：摘要行「读取 1 个文件」比那一行本身
    //   信息更少 —— 它把文件名藏起来了。而程序只派发一两次调用是常见形态（改个名、
    //   查一次天气），此时逐行显示既清楚又不长。⇒ 项数 ≤1 一律不折叠。
    if (noise.size <= 1) return subs.map { TraceRow.Single(it) }
    val firstNoise = subs.indexOfFirst { !isOwnRow(it) }
    val out = ArrayList<TraceRow>(subs.size)
    subs.forEachIndexed { idx, s ->
        if (idx == firstNoise) out.add(TraceRow.Group(noise))
        if (isOwnRow(s)) out.add(TraceRow.Single(s))
    }
    return out
}

/**
 * 本轮成本（右下角）。
 *
 * ★ 为什么挂在「过程」区块里、而不是气泡正文旁：这一行回答的是"这次**过程**花了多少" ——
 *   它是过程的一部分（跑了几轮工具循环、几次模型调用），和步骤时间线是同一个疑问的两半。
 *   放在气泡上会让人以为在描述那段回复的长度。
 *
 * ⚠️ **拿不到用量就不编数字**：服务端没返回 usage 时显示"用量未知"，而不是"输入 0 / 输出 0" ——
 *   后者是**错误信息**，比不显示更糟（用户会拿它当账单）。
 */
/**
 * 气泡内的紧凑成本行（无过程卡时的兜底出口，见调用处注释）。
 *
 * 复用 [usageCostText] —— 与 [TraceCostLine] 同一份文案生成逻辑，
 * 不另写一套格式化（否则两处口径迟早漂移）。
 */
@Composable
private fun InlineCostText(usage: MsgUsage) {
    val ctx = LocalContext.current
    val text = remember(usage) { usageCostText(ctx, usage) } ?: return
    Text(
        text = text,
        color = BrewDim,
        fontSize = 10.sp,
        // 📌 右对齐靠 Row 的 Arrangement.End 更稳；这里用 fillMaxWidth + 文本右对齐，
        //不依赖 ColumnScope.align（那要求调用点必须处在 ColumnScope 内，脆）。
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        textAlign = TextAlign.End,
    )
}

@Composable
private fun TraceCostLine(usage: MsgUsage?) {
    val ctx = LocalContext.current
    if (usage == null) return
    val text = remember(usage) { usageCostText(ctx, usage) } ?: return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 7.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Text(text = text, color = BrewDim, fontSize = 11.sp)
    }
}

/**
 * 成本文案（纯函数，可单测）。
 *
 * Token 展示口径（2026-09-25 用户要求）：不再拆"输入 / 输出"，只报**合计用量** ——
 * 用户关心的是"这轮花了多少"，输入输出拆分是账单视角不是对话视角。
 * ⚠️ 服务端只给了一半（通常只回 prompt）时是**部分未知**：合计后加 ≥ 前缀表达下界，
 * 不兜 0 —— 那是错误信息，比不显示更糟。
 *
 * @return null = 没有任何可展示的信息（USAGE 全空）；否则返回要显示的一行
 */
internal fun usageCostText(context: Context, usage: MsgUsage): String? {
    val parts = ArrayList<String>(4)
    val input = usage.inputTokens
    val output = usage.outputTokens
    if (input != null || output != null) {
        val total = (input ?: 0) + (output ?: 0)
        val partial = input == null || output == null
        parts.add(
            context.getString(
                R.string.chat_trace_cost_tokens,
                (if (partial) "≥" else "") + fmtTokens(total),
            )
        )
    }
    // 前缀缓存命中（2026-09-26 P0）：只在服务端给过该字段时显示 —— 它是「system 消息
    // 逐字节稳定」优化的直接度量，连续为 0 说明前缀稳定性退化了（轮变内容又混回了头部）
    usage.promptCacheHitTokens?.let {
        parts.add(context.getString(R.string.chat_trace_cost_cache_hit, fmtTokens(it)))
    }
    usage.modelCalls?.takeIf { it > 0 }?.let {
        parts.add(context.getString(R.string.chat_trace_cost_calls, it))
    }
    usage.elapsedMs?.takeIf { it >= 0 }?.let {
        parts.add(context.getString(R.string.chat_trace_cost_elapsed, fmtElapsed(it)))
    }
    if (parts.isEmpty()) return context.getString(R.string.chat_trace_cost_unknown)
    return parts.joinToString(" · ")
}

/** token 数紧凑显示：1234 → 1.2k（面板很窄，四位数字会把一行撑开） */
internal fun fmtTokens(n: Int): String = when {
    n < 1000 -> n.toString()
    n < 100_000 -> String.format(java.util.Locale.US, "%.1fk", n / 1000.0)
    else -> String.format(java.util.Locale.US, "%.0fk", n / 1000.0)
}

/** 耗时紧凑显示：842ms / 2.0s / 1m12s */
internal fun fmtElapsed(ms: Long): String = when {
    ms < 1000L -> "${ms}ms"
    ms < 60_000L -> String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
    else -> "${ms / 60_000L}m${(ms % 60_000L) / 1000L}s"
}

/**
 * ★ 等待秒数（2026-10-12）：进行中的步骤显示「已等待 Ns」。
 *
 * 为什么要有：真机实例（贪吃蛇白屏修复）里有多处 23~38s 的长间隙——模型整段生成
 * save_code_file 参数、用户在审批弹窗犹豫——期间过程行只有转圈，用户不知道是
 * "卡死了"还是"在干活"。跳动的秒数给等待一个**刻度**，是最低成本的"生命感"。
 *
 * [key] 是步骤 key：remember 依它记首帧时间，同 key 的状态覆盖（RUNNING→终态）不重置。
 * ≥5s 才显示（快工具不闪数字）；仅 [AgentStep.State.RUNNING] 与
 * [AgentStep.State.AWAITING_CONFIRM]（等你确认也是等待，且秒数能暴露"弹窗挂了多久"）。
 */
@Composable
private fun rememberRunningSeconds(state: AgentStep.State, key: String): Int? {
    val running = state == AgentStep.State.RUNNING || state == AgentStep.State.AWAITING_CONFIRM
    val startedAt = remember(key) { System.currentTimeMillis() }
    var elapsed by remember(key) { mutableIntStateOf(0) }
    if (!running) return null
    LaunchedEffect(key) {
        while (true) {
            elapsed = ((System.currentTimeMillis() - startedAt) / 1000L).toInt()
            delay(1000)
        }
    }
    return elapsed.takeIf { it >= 5 }
}

/**
 * 折叠态叙事行文案（2026-12-08）：标签说动作，detail 补"此刻具体内容"。
 *
 * - 思考：`正在思考 · <最新推理尾巴>`（服务层 RUNNING 预览走 compactTail，见 AgentStep.thinking）
 * - 工具：`当前时间 · 参数摘要`；等你确认的步骤 detail 末尾本就带"等你确认"类说明
 * - detail 为空（框架短步骤早期历史）退化为纯标签，不输出悬空的 ` · `
 *
 * ⚠️ 这里**只读已有字段**，不引 Context、不查 ToolRegistry 之外的表 —— 叙事行每秒
 * 都可能随流式更新重组，必须保持便宜。
 */
@Composable
private fun currentNarrativeText(step: AgentStep): String {
    val label = stepText(step)
    val extra = traceHeadline(step.detail)
    return if (extra.isBlank()) label else "$label · $extra"
}

/**
 * 过程行 detail 的**一句话口径**（2026-12-08 用户：\"大厂过程很简单，一句话说明白\"）。
 *
 * `AgentStep.tool()` 把终态 detail 拼成 `参数 → 结果`（240 字符上限），
 * 主视图再整段铺 3 行 —— 用户看到的是 `url: https://… → 标题 · 正文前 200 字…`，
 * 读到第二个箭头已经不知道重点。
 *
 * 这里只做**展示层收窄**：默认显示箭头前的对象句（`url: https://…`），
 * 结果原文留给展开区（[TraceStepRow] 的 `detailExpanded`）。
 * - 无箭头（产物行 / 只读行 / 老历史）原样返回，不误伤本来就是一句话的 detail。
 * - **纯函数、零落盘改动**：历史消息自动跟着变简洁，眼镜端读的是原始 detail，不受影响。
 */
internal fun traceHeadline(detail: String): String {
    val text = detail.trim()
    return text.substringBefore(" → ", text).trim()
}

/** 过程时间线中的一步：状态色圆点 + 图标 + 标题（工具名/思考文案）+ 摘要 */
@Composable
private fun TraceStepRow(
    step: AgentStep,
    /** C2：失败步骤的重试入口；null = 不可重试（非只读工具 / 无回调） */
    onRetry: (() -> Unit)? = null,
    retrying: Boolean = false,
) {
    val color = when (step.state) {
        AgentStep.State.RUNNING -> BrewAmber
        // ★ 与 RUNNING 同色（进行中），但文案不同 —— 关键区别是"现在轮到你"而不是"我在忙"
        AgentStep.State.AWAITING_CONFIRM -> BrewAmber
        AgentStep.State.OK -> BrewSuccess
        AgentStep.State.FAILED -> BrewRed
        // 中性灰：用户自己点的取消是**他的决定**，不是错误，不该显示成红色失败
        AgentStep.State.CANCELLED -> BrewMuted
    }
    // 思考全文展开/收起：detail 只压一行预览，fullText 是整段推理（落盘限长 8000）
    var thinkExpanded by remember(step.key) { mutableStateOf(false) }
    val expandable = step.kind == AgentStep.Kind.THINKING && step.fullText.isNotBlank()
    // RUNNING 态的圆点做呼吸动画（"它在忙"）；AWAITING_CONFIRM 刻意不呼吸 ——
    // 静止 = "在等你"，动态 = "在干活"，两种等待肉眼可分
    val dotAlpha = if (step.state == AgentStep.State.RUNNING) {
        val transition = rememberInfiniteTransition(label = "stepDot")
        transition.animateFloat(
            initialValue = 0.3f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                tween(durationMillis = 650, easing = LinearEasing),
                RepeatMode.Reverse,
            ),
            label = "stepDotAlpha",
        ).value
    } else {
        1f
    }
    Row(modifier = Modifier
        .fillMaxWidth()
        .padding(top = 7.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .graphicsLayer { alpha = dotAlpha }
                .size(6.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            // ★ 等待秒数：进行中步骤右端显示「已等待 Ns」（≥5s 才出现，见 helper KDoc）
            val waitSec = rememberRunningSeconds(step.state, step.key)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Icon(
                    // 图标映射唯一产地：StepIconMap（Kind 一级 + TOOL 按域二级，
                    // 与眼镜端 iconId 契约同源，见 StepIconMap 类注释）
                    imageVector = StepIconMap.iconOf(step.kind, step.title),
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stepText(step),
                    color = BrewText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (waitSec != null) {
                    Text(
                        text = stringResource(R.string.chat_trace_waiting_secs, waitSec),
                        color = BrewDim,
                        fontSize = 10.sp,
                        maxLines = 1,
                    )
                } else {
                    // ★ 终态耗时（2026-10-12 对标 Codex）：这步实际花了多久。
                    //   与等待秒数互斥（一个在跑一个已结束）；null = 旧历史没这数据，不占位。
                    step.durationMs?.let { dur ->
                        Text(
                            text = fmtElapsed(dur),
                            color = BrewDim,
                            fontSize = 10.sp,
                            maxLines = 1,
                        )
                    }
                }
                // ★ C2 单步重试入口（2026-12-08）：只有只读工具的失败行才有 onRetry。
                //   "重试中"时禁用，防同一行被连点两次跑出两个副作用请求。
                if (onRetry != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(
                            if (retrying) R.string.chat_step_retrying else R.string.chat_step_retry
                        ),
                        color = if (retrying) BrewDim else BrewChat,
                        fontSize = 10.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(BrewRadiusSmall))
                            .clickable(enabled = !retrying) { onRetry() }
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            if (expandable) {
                Text(
                    text = if (thinkExpanded) step.fullText else step.detail,
                    color = BrewMuted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    maxLines = if (thinkExpanded) 30 else 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp)
                        .clickable { thinkExpanded = !thinkExpanded },
                )
                Text(
                    text = stringResource(
                        if (thinkExpanded) R.string.chat_think_collapse else R.string.chat_think_expand
                    ),
                    color = BrewDim,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .clickable { thinkExpanded = !thinkExpanded },
                )
            } else if (step.detail.isNotBlank()) {
                // ★ TOOL/其他步骤 detail 也需要展开（2026-12-07 用户反馈：运行程序的
                // description 被 3 行截断，看不到完整 console 输出/程序说明）。
                // 与 THINKING 步骤同构：默认 3 行预览，点开展开到 30 行。
                // ★ 仅终态给展开入口（2026-12-08）：RUNNING/AWAITING_CONFIRM 的 detail
                //   只是参数/推理**预览**（背后没有更多内容），点"展开"只会把同一段
                //   文本换个大行数重排一遍 —— 假按钮。终态才有结果摘要可展开。
                var detailExpanded by remember(step.key) { mutableStateOf(false) }
                val waiting = step.state == AgentStep.State.RUNNING ||
                    step.state == AgentStep.State.AWAITING_CONFIRM
                // ★ 2026-12-08 一句话口径：默认只显示箭头前的对象句，结果原文点开才看。
                //   有结果段（含 " → "）也算可展开 —— 否则用户没法核对工具返回的细节。
                val headline = traceHeadline(step.detail)
                val hasResult = headline != step.detail.trim()
                val detailExpandable = !waiting &&
                    (step.detail.length > 80 || step.detail.contains('\n') || hasResult)
                Text(
                    text = if (detailExpanded) step.detail else headline,
                    color = BrewMuted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    maxLines = if (detailExpanded) 30 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .then(if (detailExpandable) Modifier.clickable { detailExpanded = !detailExpanded } else Modifier),
                )
                if (detailExpandable) {
                    Text(
                        text = stringResource(
                            if (detailExpanded) R.string.chat_think_collapse else R.string.chat_think_expand
                        ),
                        color = BrewDim,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .clickable { detailExpanded = !detailExpanded },
                    )
                }
            }
            // ★ 文件产物（2026-10-10）：可点开预览的文件芯片。
            //   放在 detail **之后**而不是之前：detail 是"这一步发生了什么"，
            //   芯片是"它动了哪些文件" —— 后者是对前者的展开，不该抢主位。
            //   非 TOOL 类步骤（思考/计划/压缩）不会有 artifacts，这里天然短路。
            ArtifactChips(step.artifacts)
            // ★ apply_patch 的着色 diff 卡（2026-10-12 对标 Codex）：改动内容可见
            DiffBlock(step)
        }
    }
}

/**
 * 命令类工具（[AgentStep.command] 非空）的**专用命令卡**。
 *
 * ## 为什么单独一张卡（对齐 Claude Code / Cursor / Warp 的「命令块」）
 * 通用工具行把「命令」和「退出码」拍平进一句 [AgentStep.detail]：没有 monospace 区分、
 * 没有独立状态位 —— 跟"读取文件"长得一模一样，用户读不出"它在跑一条命令"。
 * 这张卡把三者分开：shell 图标 + 命令（monospace 内嵌块）+ 状态徽标 + 可展开的输出。
 *
 * ## 输出默认收起（2026-10-10 用户拍板）
 * 命令回显可能是长日志（落盘已按 [AgentStep.MAX_OUTPUT_CHARS] 截断），直接铺开会把对话
 * 撑成瀑布。收起时只留**首行**（通常是「退出码 0」），点"展开输出"看其余行。
 *
 * ⚠️ [AgentStep.output] 是**展示副本**，只在本机渲染 —— 不进模型上下文，不消耗 token。
 */
@Composable
private fun CommandStepCard(step: AgentStep) {
    val color = when (step.state) {
        AgentStep.State.RUNNING -> BrewAmber
        // 与 RUNNING 同色，但文案是"等你确认"（见 AgentStep.State.AWAITING_CONFIRM）
        AgentStep.State.AWAITING_CONFIRM -> BrewAmber
        AgentStep.State.OK -> BrewSuccess
        AgentStep.State.FAILED -> BrewRed
        // 中性：用户自己点的取消不是错误，不该显示成红色失败
        AgentStep.State.CANCELLED -> BrewMuted
    }
    var expanded by remember(step.key) { mutableStateOf(false) }
    // 首行 = 摘要（「退出码 0」这类，收起时也显示）；其余行 = 点开才看的部分
    val lines = step.output.orEmpty().lines()
    val headIdx = lines.indexOfFirst { it.isNotBlank() }
    val summary = if (headIdx >= 0) lines[headIdx].trim() else ""
    val rest = if (headIdx >= 0) lines.drop(headIdx + 1).joinToString("\n").trim() else ""
    val expandable = rest.isNotBlank()
    // 是否被落盘截断：与 AgentStep.clipKeepLines 的阈值同源（见 MAX_OUTPUT_CHARS）
    val truncated = (step.output?.length ?: 0) >= AgentStep.MAX_OUTPUT_CHARS

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 7.dp)
            .clip(RoundedCornerShape(BrewRadiusSmall))
            .background(BrewPanelAlt)
            .border(1.dp, BrewBorder, RoundedCornerShape(BrewRadiusSmall))
            .padding(horizontal = 9.dp, vertical = 7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Outlined.Terminal,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = stepText(step),
                color = BrewText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            // ★ 等待秒数：与通用工具行同一 helper（RUNNING/等你确认 ≥5s 才显示）
            val waitSec = rememberRunningSeconds(step.state, step.key)
            if (waitSec != null) {
                Text(
                    text = stringResource(R.string.chat_trace_waiting_secs, waitSec),
                    color = BrewDim,
                    fontSize = 10.sp,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = cmdStateLabel(step.state),
                color = color,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            // ★ 终态耗时（2026-10-12 对标 Codex）：与通用工具行同一口径（fmtElapsed）
            step.durationMs?.let { dur ->
                Spacer(Modifier.width(6.dp))
                Text(
                    text = fmtElapsed(dur),
                    color = BrewDim,
                    fontSize = 10.sp,
                    maxLines = 1,
                )
            }
        }
        // 命令本体：monospace + 内嵌底色块 —— "这是一条命令"的形状语言
        step.command?.takeIf { it.isNotBlank() }?.let { cmd ->
            Spacer(Modifier.height(5.dp))
            Text(
                text = cmd,
                color = BrewTextBright,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(BrewRadiusSmall))
                    .background(BrewBg)
                    .padding(horizontal = 7.dp, vertical = 5.dp),
            )
        }
        // 「等你确认」这类说明（[AgentStep.awaitingConfirm] 的 detail）照实显示
        if (step.detail.isNotBlank()) {
            Text(
                text = step.detail,
                color = BrewMuted,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (summary.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = summary,
                color = if (step.state == AgentStep.State.OK) BrewMuted else color,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (expandable && expanded) {
            Text(
                text = rest,
                color = BrewMuted,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 30,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 3.dp),
            )
            if (truncated) {
                Text(
                    text = stringResource(R.string.chat_cmd_output_truncated),
                    color = BrewDim,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (expandable) {
            Text(
                text = stringResource(
                    if (expanded) R.string.chat_cmd_output_collapse else R.string.chat_cmd_output_expand,
                ),
                color = BrewDim,
                fontSize = 10.sp,
                modifier = Modifier
                    .padding(top = 3.dp)
                    .clickable { expanded = !expanded },
            )
        }
    }
}

/** 命令卡右上角的状态徽标文案（配色与 [CommandStepCard] 同源） */
@Composable
private fun cmdStateLabel(state: AgentStep.State): String = when (state) {
    AgentStep.State.RUNNING -> stringResource(R.string.chat_trace_tool_running)
    AgentStep.State.AWAITING_CONFIRM -> stringResource(R.string.chat_trace_tool_awaiting_confirm)
    AgentStep.State.OK -> stringResource(R.string.chat_cmd_state_ok)
    AgentStep.State.FAILED -> stringResource(R.string.chat_cmd_state_failed)
    AgentStep.State.CANCELLED -> stringResource(R.string.chat_trace_tool_cancelled)
}

/**
 * apply_patch 的**着色 diff 卡**（2026-10-12 对标 Codex 的「改动可见」缺口）。
 *
 * ## 收起时只给统计行
 * `+12/−4` 一行就说清改动量；点开才看着色 diff（+绿 / −红 / 上下文灰，monospace）。
 * 补丁全文落盘已按 [AgentStep.MAX_DIFF_CHARS] 截断，展开超限时如实话注"已截断"。
 *
 * ⚠️ [AgentStep.diff] 是**展示副本**（与 output 同一条纪律）：只进本地 UI 与聊天历史，
 * 不进模型上下文 —— 展示多长都不花 token。旧历史没有该字段 → null 短路，自动退回旧行。
 */
@Composable
private fun DiffBlock(step: AgentStep) {
    val diff = step.diff?.takeIf { it.isNotBlank() } ?: return
    var expanded by remember(step.key) { mutableStateOf(false) }
    // 统计行直接从展示文本数前缀 —— 与渲染同源，保证数字和颜色行永远对得上
    var added = 0
    var removed = 0
    diff.lines().forEach { l ->
        when {
            l.startsWith("+") -> added++
            l.startsWith("-") -> removed++
        }
    }
    // 逐行着色一次构建（remember：同 diff 不重复算；落盘已截断 ⇒ 最多几千字符）
    val styled = remember(diff) {
        buildAnnotatedString {
            diff.lines().forEachIndexed { i, line ->
                if (i > 0) append('\n')
                val c = when {
                    line.startsWith("+") -> BrewSuccess
                    line.startsWith("-") -> BrewRed
                    else -> BrewMuted
                }
                withStyle(SpanStyle(color = c)) { append(line) }
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 5.dp)
            .clip(RoundedCornerShape(BrewRadiusSmall))
            .background(BrewPanelAlt)
            .border(1.dp, BrewBorder, RoundedCornerShape(BrewRadiusSmall))
            .padding(horizontal = 9.dp, vertical = 6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
        ) {
            Text(
                // 统计行：改动量的最低成本摘要（Codex 的 apply_patch 卡同款形状）
                text = "+$added/−$removed",
                color = BrewText,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = BrewMuted,
                modifier = Modifier.size(14.dp),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = styled,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 24,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            if (diff.length >= AgentStep.MAX_DIFF_CHARS) {
                Text(
                    text = stringResource(R.string.chat_cmd_output_truncated),
                    color = BrewDim,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/**
 * 「任务计划」**图标**：常驻在输入框上方那一行（与 [ContextChip] 并列），点开独立计划浮层（[PlanSheet]）。
 *
 * ## 形态由来（2026-10-12 用户要求）
 * ①图标要在这一行（不在聊天流里）；②与上下文图标**并列**显示。⇒ 只画一个图标：
 * 计划状态全由**颜色**表达（全部完成=绿 / 本轮进行中=琥珀 / 无计划或已收尾未完成=弱色），
 * 文字（"任务计划"、`2/5`）都收进弹层，避免底栏堆字、也避免两个入口一高一低。
 *
 * ★ 恒常可见（`step` 可为 null）：用户找不到入口会以为"这功能没了"；没有计划时点开
 * [PlanSheet] 会给一句"当前没有任务计划"。
 */
@Composable
internal fun PlanChip(step: AgentStep?, onClick: () -> Unit) {
    val steps = step?.planSteps.orEmpty()
    val allDone = steps.isNotEmpty() && steps.all { it.status == "done" }
    val live = step != null && isPlanLive(step)
    Icon(
        imageVector = Icons.Outlined.Checklist,
        contentDescription = stringResource(R.string.chat_plan_title),
        tint = when {
            allDone -> BrewSuccess
            live -> BrewAmber
            else -> BrewMuted
        },
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable { onClick() }
            .padding(horizontal = 6.dp, vertical = 5.dp)
            .size(16.dp),
    )
}

/**
 * 任务计划浮层（底部弹层）：计划的**唯一完整视图**。
 *
 * - 头部：图标（最左）+ 标题 + 完成度 + 收起/展开箭头；
 * - 点头部 = 在「整份清单」与「只有标题」之间切换（用户要的"手动缩小展开"）；
 * - 下划 / 点遮罩 = 关闭（[onDismiss]）；入口在输入框上方那一行的 [PlanChip]，可再次点开。
 *
 * ★ `step` 可为 null（2026-10-12）：入口图标**恒常可见**，而此时可能一条计划都还没有 ——
 *   这种情况给一句"当前没有任务计划"，而不是弹一个空壳（空白弹层会被当成"坏了"）。
 *
 * ⚠️ 内容取自**当前最新的那条计划步骤**（ChatScreen 侧实时取，见调用处）——
 * 生成过程中每一步的状态更新会直接反映在这里，不需要本组件自己做状态机。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlanSheet(step: AgentStep?, onDismiss: () -> Unit) {
    val steps = step?.planSteps.orEmpty()
    val doneCount = steps.count { it.status == "done" }
    val live = step != null && isPlanLive(step)
    val sheetState = rememberModalBottomSheetState()
    var expanded by remember { mutableStateOf(true) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = BrewPanel,
        contentColor = BrewText,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, bottom = 24.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    // 没有清单可展开时头部不该可点（点了没反应像坏了）
                    .let { m -> if (steps.isEmpty()) m else m.clickable { expanded = !expanded } }
                    .padding(vertical = 4.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Checklist,
                    contentDescription = null,
                    tint = when {
                        steps.isEmpty() -> BrewMuted
                        doneCount == steps.size -> BrewSuccess
                        live -> BrewAmber
                        else -> BrewDim
                    },
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.chat_plan_title),
                    color = BrewTextBright,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.weight(1f))
                if (steps.isNotEmpty()) {
                    Text(
                        text = "$doneCount/${steps.size}",
                        color = BrewDim,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null,
                        tint = BrewMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (steps.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.chat_plan_empty),
                    color = BrewDim,
                    fontSize = 12.sp,
                )
            } else if (expanded) {
                Spacer(Modifier.height(8.dp))
                steps.forEach { ps -> PlanStepRow(ps, live = live) }
            }
        }
    }
}

/**
 * 这份计划是否**还在跑**（决定要不要转圈 / 用琥珀色）。
 *
 * ★ 2026-10-12 修「任务清单还在转」：转圈的判据原先只看 `planSteps[].status == "in_progress"`。
 * 可那个字段只在 `update_plan` 被再次调用时才会被改写 —— 计划中途结束时它**没人去翻**，
 * 于是收尾后（甚至重启回放后）那一步会永远转圈。这里把判据换成**外层步骤的状态**：
 * 收尾时 `finishTrace` / `settleStaleTrace` 一定会把外层 RUNNING 写成终态，转圈自然停。
 */
private fun isPlanLive(step: AgentStep): Boolean =
    step.state == AgentStep.State.RUNNING || step.state == AgentStep.State.AWAITING_CONFIRM

@Composable
private fun PlanStepRow(ps: com.rokidlab.phone.ai.AgentPlan.PlanStep, live: Boolean) {
    val (tint, labelColor) = when (ps.status) {
        "done" -> BrewSuccess to BrewMuted
        "in_progress" -> BrewAmber to BrewText
        else -> BrewDim to BrewText
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // 只有"本轮还在跑"才转圈；已收尾的 in_progress 用静态 ▸ 表示（见 [isPlanLive]）
        if (ps.status == "in_progress" && live) {
            CircularProgressIndicator(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(10.dp),
                strokeWidth = 1.3.dp,
                color = BrewAmber,
            )
        } else {
            Text(
                text = when (ps.status) {
                    "done" -> "✓"
                    "in_progress" -> "▸"
                    else -> "·"
                },
                color = tint,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(12.dp),
            )
        }
        Spacer(Modifier.width(5.dp))
        Text(
            text = ps.title,
            color = labelColor,
            fontSize = 11.sp,
            lineHeight = 14.sp,
        )
    }
}

/**
 * 一步过程的标题。
 *
 * - **工具行**：把 `AgentStep.title`（模型发来的 wire name）换成**工具设置页里同一套名字** ——
 *   `get_current_time` → "当前时间"、MCP 工具 → "服务器名 · 工具名"。映射只在
 *   [ToolRegistry.displayNameOf] 一处做；查不到（伪工具、已被删除的 MCP server 的历史消息）
 *   **自动回退成原名**，不会变成空串。
 * - **思考行**：`title` 按约定是空串，文案由 [stepLabel] 本地化。
 *
 * ⚠️ 这是**纯展示层替换**：落盘/事件流/日志里仍是 wire name，所以旧历史消息也会一起变成友好名
 * （不需要数据迁移）。代价是界面名字与日志名字不一致 —— 要拿原始标识符排查请走
 * `SessionTraceDialog`。
 */
@Composable
private fun stepText(step: AgentStep): String {
    val raw = step.title
    if (step.kind == AgentStep.Kind.THINKING || raw.isBlank()) return stepLabel(step)
    return ToolRegistry.displayNameOf(raw, LocalContext.current)
}

/**
 * 一步过程的文案（工具类步骤的标题就是工具名，不走这里）。
 *
 * 服务层只发语义（kind + state），文案在这里本地化 —— 见 [AgentStep.title] 的说明。
 * - 思考：`RUNNING`「正在思考」/ `OK`「思考完毕」
 * - 知识库检索：`RUNNING`「正在检索知识库」/ `OK`「已检索知识库」
 */
@Composable
private fun stepLabel(step: AgentStep): String = when {
    // —— 知识库检索（自动 RAG）：标题恒为空，文案在这里本地化。——
    // 两态刻意都只是"检索了/在检索"，**不**在标题里说"命中/没命中" ——
    // 命中与否是数据，放在 detail 里（用户核对来源用），标题只描述动作。
    step.kind == AgentStep.Kind.KNOWLEDGE && step.state == AgentStep.State.RUNNING ->
        stringResource(R.string.chat_trace_kb_running)

    step.kind == AgentStep.Kind.KNOWLEDGE -> stringResource(R.string.chat_trace_kb_done)

    // 压缩历史：标题说动作，细节（压了多少/失败）在 detail 里
    step.kind == AgentStep.Kind.COMPRESS -> stringResource(R.string.chat_trace_compress_done)

    // ★ 收尾阶段（2026-10-10）：标题恒为空（AgentStep.SUMMARY_STEP_TITLE），
    //   文案在 UI 本地化。与"正在思考"**刻意区分**：这一段是框架在补跑文件落盘，
    //   用户误以为"它还在想"就会以为早该结束了。
    step.kind == AgentStep.Kind.SUMMARY && step.state == AgentStep.State.RUNNING ->
        stringResource(R.string.chat_trace_summary_running)

    step.kind == AgentStep.Kind.SUMMARY -> stringResource(R.string.chat_trace_summary_done)

    // ★ 框架行为（重试 / 路由降载 / 预算追加）：标题恒为空，detail 是人话短语
    step.kind == AgentStep.Kind.FRAMEWORK -> stringResource(R.string.chat_trace_framework)

    // ★ 上下文注入：标题恒为空，detail 只含**来源摘要**（不含注入内容，见 AgentStep.contextInjected）
    step.kind == AgentStep.Kind.MEMORY -> stringResource(R.string.chat_trace_memory)

    // ★ 自省：框架发现了自己的问题（重复调用 / 标记泄漏 / 诉求与动作不匹配）
    step.kind == AgentStep.Kind.REFLECT -> stringResource(R.string.chat_trace_reflect)

    // ★ 「等你点头」与「已取消」独立成文案（2026-10-06 审计修）：
    // 确认等待是 18~40s 的同步阻塞，若沿用"执行中…"，用户看到的是一个
    // 无任何说明的转圈点 —— 分不出"正在拨号"和"正在等我点头"，会以为卡死。
    step.kind == AgentStep.Kind.TOOL && step.state == AgentStep.State.AWAITING_CONFIRM ->
        stringResource(R.string.chat_trace_tool_awaiting_confirm)

    // 用户自己点的取消：用"已取消"而不是红色失败 —— 那是他的决定，不是错误
    step.state == AgentStep.State.CANCELLED -> stringResource(R.string.chat_trace_tool_cancelled)

    // 防御性兜底，不是常规路径：工具步骤的 title 按约定恒非空（见 AgentStep.tool），
    // 所以正常永远走不到这一行。之所以保留而不是删掉 —— 一旦服务层漏填了工具名，
    // 删掉它会掉进下面的思考文案里，工具步骤显示"思考完毕"比显示"执行中…"误导得多。
    step.kind == AgentStep.Kind.TOOL -> stringResource(R.string.chat_trace_tool_running)
    step.state == AgentStep.State.RUNNING -> stringResource(R.string.chat_trace_thinking)
    else -> stringResource(R.string.chat_trace_thought)
}

// ===== 运行卡片：本地交互式程序的输出流（见 InteractiveRunManager） =====
@Composable
private fun RunOutputCard(msg: ChatMsg) {
    val label = ChatStateHolder.runLabel(msg.runId!!)
    // 还在跑：实时从管理器读输出流；已结束：content 已定格（finishRunCard 收尾）
    val run = InteractiveRunManager.runs.collectAsState().value.firstOrNull { it.id == msg.runId }
    val output = run?.output?.collectAsState()?.value ?: msg.content
    val running = run != null && run.alive

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 300.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(BrewPanel)
            .border(1.dp, BrewBorder, RoundedCornerShape(10.dp)),
    ) {
        // 标题条：语言标签 + 运行状态
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BrewChat.copy(alpha = 0.12f))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = BrewChat,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(10.dp), strokeWidth = 1.5.dp, color = BrewChat)
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.chat_run_card_running), color = BrewMuted, fontSize = 10.sp)
            } else {
                Text(stringResource(R.string.chat_run_card_done), color = BrewDim, fontSize = 10.sp)
            }
        }
        // 输出区：限高滚动，新输出自动跟随到最新行
        val outScroll = rememberScrollState()
        androidx.compose.runtime.LaunchedEffect(output) {
            outScroll.animateScrollTo(outScroll.maxValue)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 180.dp)
                .verticalScroll(outScroll)
                .padding(horizontal = 10.dp, vertical = 7.dp),
        ) {
            Text(
                text = output.ifBlank { stringResource(R.string.chat_code_no_output) },
                color = BrewTextBright,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                softWrap = true,
            )
        }
    }
}
