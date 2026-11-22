package com.rokidlab.phone.store

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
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
import com.rokidlab.phone.design.BrewTextBright

// ===== 清空对话确认弹窗 =====
@Composable
internal fun ConfirmClearChatDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    BrewDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.chat_clear),
        icon = "🗑",
        color = BrewRed,
    ) {
        BrewDialogContent {
            androidx.compose.material3.Text(
                stringResource(R.string.chat_clear_confirm),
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
                text = stringResource(R.string.chat_clear),
                onClick = onConfirm,
                color = BrewRed,
            )
        }
    }
}
