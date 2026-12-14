package com.rokidlab.phone.store

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewDialog
import com.rokidlab.phone.design.BrewDialogActions
import com.rokidlab.phone.design.BrewDialogButton
import com.rokidlab.phone.design.BrewDialogContent
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewTextBright

// ===== Agent 会话记忆子页面 =====
@Composable
internal fun AgentSectionPage(
    app: LabApplication,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    var memoryEnabled by remember {
        mutableStateOf(com.rokidlab.phone.ai.AgentSessionManager.isEnabled(ctx))
    }
    var longTermEnabled by remember {
        mutableStateOf(com.rokidlab.phone.ai.LongTermMemoryManager.isEnabled(ctx))
    }
    var longTermCount by remember {
        // 只数**用户事实**：教训是 AI 自己攒的（"工具 X 失败过"），算进"已记住 N 条"会让用户
        // 看到一个对不上的数字（管理列表里只有事实，见 MemoryManageDialog）。
        mutableIntStateOf(com.rokidlab.phone.ai.LongTermMemoryManager.factItems(ctx).size)
    }
    var showClearConfirm by remember { mutableStateOf(false) }
    // 点「清空」时现算的作用域（只用于确认框文案）——0 表示本来就没有记忆，那种情况不弹框
    var clearScope by remember { mutableIntStateOf(0) }
    var showLongClearConfirm by remember { mutableStateOf(false) }
    var showMemoryManage by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BrewBg)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.agent_section_title),
                    color = BrewTextBright,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onBack) {
                    Text(stringResource(R.string.back_btn), color = BrewChat, fontWeight = FontWeight.Bold)
                }
            }
            Text(
                text = stringResource(R.string.agent_section_subtitle),
                color = BrewMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(16.dp))

            // 会话记忆开关
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(BrewPanel)
                    .border(1.dp, BrewBorder, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.agent_memory_switch),
                        color = BrewTextBright,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.agent_memory_switch_hint),
                        color = BrewMuted,
                        fontSize = 11.sp,
                    )
                }
                Switch(
                    checked = memoryEnabled,
                    onCheckedChange = {
                        memoryEnabled = it
                        com.rokidlab.phone.ai.AgentSessionManager.setEnabled(ctx, it)
                    },
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = BrewChat,
                        uncheckedTrackColor = BrewPanelHi,
                        checkedThumbColor = BrewBg,
                        uncheckedThumbColor = BrewMuted,
                    ),
                )
            }

            Spacer(Modifier.height(16.dp))
            // 会话信息
            Text(
                text = stringResource(R.string.agent_memory_info),
                color = BrewMuted,
                fontSize = 12.sp,
            )

            Spacer(Modifier.height(20.dp))
            // 清空会话记忆按钮
            Button(
                onClick = {
                    // 先看有没有东西可清：一条记忆都没有时弹确认框是纯噪音，直接给一句反馈
                    val n = com.rokidlab.phone.ai.AgentSessionManager.memorySessionCount(ctx)
                    if (n <= 0) {
                        Toast.makeText(ctx, ctx.getString(R.string.agent_memory_none), Toast.LENGTH_SHORT).show()
                    } else {
                        clearScope = n
                        showClearConfirm = true
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = BrewPanel,
                    contentColor = BrewChat,
                ),
            ) {
                Icon(
                    imageVector = Icons.Filled.DeleteSweep,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.agent_memory_clear), fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = BrewBorder)
            Spacer(Modifier.height(16.dp))

            // 长期记忆开关（跨会话记住用户偏好）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(BrewPanel)
                    .border(1.dp, BrewBorder, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.agent_longterm_switch),
                        color = BrewTextBright,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.agent_longterm_switch_hint),
                        color = BrewMuted,
                        fontSize = 11.sp,
                    )
                }
                Switch(
                    checked = longTermEnabled,
                    onCheckedChange = {
                        longTermEnabled = it
                        com.rokidlab.phone.ai.LongTermMemoryManager.setEnabled(ctx, it)
                    },
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = BrewChat,
                        uncheckedTrackColor = BrewPanelHi,
                        checkedThumbColor = BrewBg,
                        uncheckedThumbColor = BrewMuted,
                    ),
                )
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.agent_longterm_info, longTermCount),
                color = BrewMuted,
                fontSize = 12.sp,
            )

            Spacer(Modifier.height(20.dp))
            // 查看与编辑（方案 §4.3.3a）：记忆此前用户**看不见、改不了、删不掉** ——
            // 一个"替你记住这些事情"的功能，用户无法核对和纠正，是隐私功能上的硬伤。
            Button(
                onClick = { showMemoryManage = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = BrewChat,
                    contentColor = BrewBg,
                ),
            ) {
                Icon(
                    imageVector = Icons.Filled.Edit,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.agent_longterm_manage), fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.height(10.dp))
            // 清空长期记忆按钮
            Button(
                onClick = { showLongClearConfirm = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = BrewPanel,
                    contentColor = BrewChat,
                ),
            ) {
                Icon(
                    imageVector = Icons.Filled.DeleteSweep,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.agent_longterm_clear), fontWeight = FontWeight.Medium)
            }
        }
    }

    if (showMemoryManage) {
        MemoryManageDialog(
            onDismiss = { showMemoryManage = false },
            onChanged = {
                longTermCount = com.rokidlab.phone.ai.LongTermMemoryManager.factItems(ctx).size
            },
        )
    }

    if (showClearConfirm) {
        BrewDialog(
            onDismiss = { showClearConfirm = false },
            title = stringResource(R.string.agent_memory_clear),
            iconVector = Icons.Filled.Psychology,
            color = BrewRed,
        ) {
            BrewDialogContent {
                androidx.compose.material3.Text(
                    stringResource(R.string.agent_memory_clear_confirm, clearScope),
                    color = BrewMuted,
                    fontSize = 14.sp,
                )
            }
            BrewDialogActions {
                BrewDialogButton(
                    text = stringResource(R.string.chat_key_dialog_cancel),
                    onClick = { showClearConfirm = false },
                    color = BrewMuted,
                )
                Spacer(Modifier.width(8.dp))
                BrewDialogButton(
                    text = stringResource(R.string.confirm),
                    onClick = {
                        com.rokidlab.phone.ai.AgentSessionManager.clearAll(ctx)
                        showClearConfirm = false
                        Toast.makeText(ctx, ctx.getString(R.string.agent_memory_cleared), Toast.LENGTH_SHORT).show()
                    },
                    color = BrewRed,
                )
            }
        }
    }

    if (showLongClearConfirm) {
        BrewDialog(
            onDismiss = { showLongClearConfirm = false },
            title = stringResource(R.string.agent_longterm_clear),
            iconVector = Icons.Filled.Storage,
            color = BrewRed,
        ) {
            BrewDialogContent {
                androidx.compose.material3.Text(
                    stringResource(R.string.agent_longterm_clear_confirm),
                    color = BrewMuted,
                    fontSize = 14.sp,
                )
            }
            BrewDialogActions {
                BrewDialogButton(
                    text = stringResource(R.string.chat_key_dialog_cancel),
                    onClick = { showLongClearConfirm = false },
                    color = BrewMuted,
                )
                Spacer(Modifier.width(8.dp))
                BrewDialogButton(
                    text = stringResource(R.string.confirm),
                    onClick = {
                        com.rokidlab.phone.ai.LongTermMemoryManager.clear(ctx)
                        longTermCount = 0
                        showLongClearConfirm = false
                        Toast.makeText(ctx, ctx.getString(R.string.agent_longterm_cleared), Toast.LENGTH_SHORT).show()
                    },
                    color = BrewRed,
                )
            }
        }
    }
}
