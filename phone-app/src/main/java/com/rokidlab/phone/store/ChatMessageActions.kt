package com.rokidlab.phone.store

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewTextBright

/**
 * 消息操作菜单。
 *
 * Agent 场景比闲聊更易出错（工具选错、参数错、多步跑偏），而此前用户唯一的补救
 * 是把问题重打一遍。这里给出四个动作：复制 / 编辑重发 / 重新生成 / 删除。
 *
 * 选项按消息类型收敛 —— 对用户消息显示「编辑重发」，对 AI 消息显示「重新生成」，
 * 两者不共存；这样每屏最多 3 项，不需要二级菜单。
 *
 * @param canRegenerate 轮号已记录且前面有用户提问的 AI 消息（检查点回溯，2026-11-22 起
 *   不再限定最后一条 —— 中间历史同样支持，[ChatScreen.regenerate] 会把这条之后的内容一并回退）
 */
@Composable
internal fun ChatMessageActionsDialog(
    msg: ChatMsg,
    canRegenerate: Boolean,
    /** 引用这条消息（挂到下一轮上下文）—— 用户与 AI 消息都能引 */
    onQuote: () -> Unit,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onRegenerate: () -> Unit,
    /**
     * 反馈标记（P1-8 恢复）：1=有用 -1=没用 null=取消；传 null 回调本身表示不显示入口。
     *
     * ★ 2026-11-29 收口：**默认值直连 [ChatStateHolder.setFeedback]**，调用方不必再传 Lambda。
     *   原因不只是省事 —— `ChatScreenKt.ChatModule` 已顶到 ART 校验器的方法体上限
     *   （registers=357 / insns=27409，2026-11-21 与 11-29 两次真机 VerifyError），
     *   而 `actionTarget?.let{}` 是 inline，传进去的 Lambda 会内联进 ChatModule 主方法体。
     *   收口到这里 = 主方法零净增。
     */
    onFeedback: ((Int?) -> Unit)? = { ChatStateHolder.setFeedback(msg.id, it) },
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    // P1-8：反馈写入后 ChatStateHolder 会用新实例替换同 id 消息，这里取**最新快照**，
    // 菜单里的选中态高亮才能立刻刷新（用调用方传进来的旧实例会看不到自己的操作）。
    // ⚠️ 这段必须留在本函数内、不能挪回 ChatModule：那里已顶到 ART 方法体上限，
    //    多一行就 VerifyError（2026-11-21 / 2026-11-29 两次装机踩过）。
    val shown = ChatStateHolder.messages.firstOrNull { it.id == msg.id } ?: msg
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BrewPanel)
                .border(1.dp, BrewBorder, RoundedCornerShape(16.dp))
                .padding(vertical = 8.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_msg_actions),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
            )
            ActionItem(
                icon = Icons.Filled.FormatQuote,
                label = stringResource(R.string.chat_msg_quote),
                onClick = onQuote,
            )
            ActionItem(
                icon = Icons.Filled.ContentCopy,
                label = stringResource(R.string.chat_msg_copy),
                onClick = onCopy,
            )
            if (msg.isUser) {
                ActionItem(
                    icon = Icons.Filled.Edit,
                    label = stringResource(R.string.chat_msg_edit),
                    onClick = onEdit,
                )
            } else if (canRegenerate) {
                ActionItem(
                    icon = Icons.Filled.Refresh,
                    label = stringResource(R.string.chat_msg_regenerate),
                    onClick = onRegenerate,
                )
            }
            // P1-8 恢复反馈入口。当初移除的理由是"点完无反馈感"——这次解决它：
            // ① 选中项高亮 + 文案变「已标记…（再点取消）」；② 菜单底部明示"仅本地记录不上传"。
            // 再点同一项 = 取消（传 null），与 ChatStateHolder.setFeedback 的三态语义一致。
            if (onFeedback != null && !shown.isUser) {
                val helpful = shown.feedback == 1
                val unhelpful = shown.feedback == -1
                ActionItem(
                    icon = Icons.Filled.ThumbUp,
                    label = stringResource(
                        if (helpful) R.string.chat_msg_feedback_helpful_done
                        else R.string.chat_msg_feedback_helpful,
                    ),
                    highlight = helpful,
                    onClick = { onFeedback(if (helpful) null else 1) },
                )
                ActionItem(
                    icon = Icons.Filled.ThumbDown,
                    label = stringResource(
                        if (unhelpful) R.string.chat_msg_feedback_unhelpful_done
                        else R.string.chat_msg_feedback_unhelpful,
                    ),
                    highlight = unhelpful,
                    onClick = { onFeedback(if (unhelpful) null else -1) },
                )
                Text(
                    text = stringResource(R.string.chat_msg_feedback_hint),
                    color = BrewMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 46.dp, top = 2.dp, bottom = 4.dp),
                )
            }
            ActionItem(
                icon = Icons.Filled.Delete,
                label = stringResource(R.string.chat_msg_delete),
                danger = true,
                onClick = onDelete,
            )
        }
    }
}

/** 菜单项（图标 + 文字，整行可点） */
@Composable
private fun ActionItem(
    icon: ImageVector,
    label: String,
    danger: Boolean = false,
    highlight: Boolean = false,
    onClick: () -> Unit,
) {
    // 选中态用强调色（P1-8）：点完立刻可见，解决当初移除反馈入口的"无反馈感"理由
    val tint = when {
        highlight -> com.rokidlab.phone.design.BrewChat
        danger -> BrewRed
        else -> BrewTextBright
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = label,
            color = tint,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

// 注：原先这里有一个 `EditMessageDialog`（独立弹窗里改用户消息）。**已删除** ——
// 编辑重发现在**就地发生在底部输入框**（`ChatScreen.startEdit` / `cancelEdit` + 输入框上方的
// 编辑横幅），理由见 `startEdit` 的注释：编辑与"重新说一遍"是同一次输入动作，
// 另开窗口还要在两个文本框之间切，且弹窗会盖住用户正看着的上下文。
// 这里刻意不留一个"万一以后还要弹窗"的实现 —— 留着就会有人用回它。
