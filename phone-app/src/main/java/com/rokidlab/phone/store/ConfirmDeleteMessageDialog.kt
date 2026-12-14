package com.rokidlab.phone.store

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokidlab.phone.R
import com.rokidlab.phone.design.BrewDialog
import com.rokidlab.phone.design.BrewDialogActions
import com.rokidlab.phone.design.BrewDialogButton
import com.rokidlab.phone.design.BrewDialogContent
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewRed

// ===== 删除单条消息确认弹窗（2026-12-08 审计修）=====
//
// 审计发现：消息菜单的「删除这条」和对话记录图里的删除都是**即点即删**，
// 而 `chat_msg_delete_title` / `chat_msg_delete_message` 两条文案早就写好了却零引用
// —— 文案在、确认框没接上。删消息不可恢复，跟「清空对话」和「产物恢复」的确认纪律
// 也不一致，补上这一层。
//
// 两处入口共用本组件（文案只维护一份）：
//   · 消息操作菜单：`confirming` 为真时**替换**整个菜单窗口（同一时刻只有一个窗口）
//   · 对话记录图：叠在记录图之上（那边正在看图，不能把图卸载掉丢状态）
@Composable
internal fun ConfirmDeleteMessageDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    BrewDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.chat_msg_delete_title),
        iconVector = Icons.Filled.Delete,
        color = BrewRed,
    ) {
        BrewDialogContent {
            Text(
                stringResource(R.string.chat_msg_delete_message),
                color = BrewMuted,
                fontSize = 14.sp,
            )
        }
        BrewDialogActions {
            BrewDialogButton(
                text = stringResource(R.string.chat_key_dialog_cancel),
                onClick = onDismiss,
                color = BrewMuted,
            )
            Spacer(Modifier.width(8.dp))
            BrewDialogButton(
                text = stringResource(R.string.chat_msg_delete),
                onClick = onConfirm,
                color = BrewRed,
            )
        }
    }
}
