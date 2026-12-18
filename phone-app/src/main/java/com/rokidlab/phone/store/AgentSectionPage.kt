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
import androidx.compose.material.icons.filled.VerifiedUser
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
import com.rokidlab.phone.ai.AgentSessionManager
import com.rokidlab.phone.ai.LongTermMemoryManager
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.approval.ApprovedToolMemory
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

// ===== 记忆管理子页面 =====
//
// 2026-12-17 记忆边界收口：这一页原来叫「会话记忆」，把两类**生命周期完全不同**的东西
// 混在一屏里 —— 会话记忆（每对话独立）和长期记忆（全局共享），文案也只说"各自保存/共享"，
// 用户根本分不清「清空对话」到底清了哪层、会不会把"记住我生日"也清掉。
// 现在明确拆成两个带标题与副标题的区块，并把清理范围、来源、教训（AI 自动攒的）都摊开：
// 每层都能看、能改、能删、能关 —— 这是大厂 memory 功能的共同底线。
@Composable
internal fun AgentSectionPage(
    app: LabApplication,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    var memoryEnabled by remember {
        mutableStateOf(AgentSessionManager.isEnabled(ctx))
    }
    var longTermEnabled by remember {
        mutableStateOf(LongTermMemoryManager.isEnabled(ctx))
    }
    // 两类分开计数（口径与 StatusToolProvider / 管理弹窗完全一致：事实 + 教训各报各的）
    var factCount by remember {
        mutableIntStateOf(LongTermMemoryManager.entries(ctx, LongTermMemoryManager.KIND_FACT).size)
    }
    var lessonCount by remember {
        mutableIntStateOf(LongTermMemoryManager.entries(ctx, LongTermMemoryManager.KIND_LESSON).size)
    }
    var showClearConfirm by remember { mutableStateOf(false) }
    // 点「清空」时现算的作用域（只用于确认框文案）——0 表示本来就没有记忆，那种情况不弹框
    var clearScope by remember { mutableIntStateOf(0) }
    var showLongClearConfirm by remember { mutableStateOf(false) }
    var showMemoryManage by remember { mutableStateOf(false) }
    var showAlwaysAllow by remember { mutableStateOf(false) }
    var allowedTools by remember { mutableStateOf(listOf<String>()) }

    fun refreshLongTermCounts() {
        factCount = LongTermMemoryManager.entries(ctx, LongTermMemoryManager.KIND_FACT).size
        lessonCount = LongTermMemoryManager.entries(ctx, LongTermMemoryManager.KIND_LESSON).size
    }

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

            // ── 区块一：会话记忆（每个对话独立） ──
            SectionHeader(
                title = stringResource(R.string.agent_memory_section_title),
                subtitle = stringResource(R.string.agent_memory_section_subtitle),
            )
            Spacer(Modifier.height(10.dp))
            SwitchCard(
                title = stringResource(R.string.agent_memory_switch),
                hint = stringResource(R.string.agent_memory_switch_hint),
                checked = memoryEnabled,
                onCheckedChange = {
                    memoryEnabled = it
                    AgentSessionManager.setEnabled(ctx, it)
                },
            )

            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.agent_memory_info),
                color = BrewMuted,
                fontSize = 12.sp,
            )

            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    // 先看有没有东西可清：一条记忆都没有时弹确认框是纯噪音，直接给一句反馈
                    val n = AgentSessionManager.memorySessionCount(ctx)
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

            Spacer(Modifier.height(22.dp))
            HorizontalDivider(color = BrewBorder)
            Spacer(Modifier.height(18.dp))

            // ── 区块二：长期记忆（全局共享） ──
            SectionHeader(
                title = stringResource(R.string.agent_longterm_section_title),
                subtitle = stringResource(R.string.agent_longterm_section_subtitle),
            )
            Spacer(Modifier.height(10.dp))
            SwitchCard(
                title = stringResource(R.string.agent_longterm_switch),
                hint = stringResource(R.string.agent_longterm_switch_hint),
                checked = longTermEnabled,
                onCheckedChange = {
                    longTermEnabled = it
                    LongTermMemoryManager.setEnabled(ctx, it)
                },
            )

            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.agent_longterm_info, factCount, lessonCount),
                color = BrewMuted,
                fontSize = 12.sp,
            )

            Spacer(Modifier.height(16.dp))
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

            Spacer(Modifier.height(22.dp))
            HorizontalDivider(color = BrewBorder)
            Spacer(Modifier.height(18.dp))

            // ── 区块三：总是允许的工具（审批记忆的撤销入口） ──
            SectionHeader(
                title = stringResource(R.string.agent_always_allow_title),
                subtitle = stringResource(R.string.agent_always_allow_hint),
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = {
                    allowedTools = ApprovedToolMemory.list()
                    showAlwaysAllow = true
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = BrewPanel,
                    contentColor = BrewChat,
                ),
            ) {
                Icon(
                    imageVector = Icons.Filled.VerifiedUser,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.agent_always_allow_manage), fontWeight = FontWeight.Medium)
            }
        }
    }

    if (showMemoryManage) {
        MemoryManageDialog(
            onDismiss = {
                showMemoryManage = false
                refreshLongTermCounts()
            },
            onChanged = { refreshLongTermCounts() },
        )
    }

    if (showAlwaysAllow) {
        BrewDialog(
            onDismiss = { showAlwaysAllow = false },
            title = stringResource(R.string.agent_always_allow_title),
            iconVector = Icons.Filled.VerifiedUser,
            color = BrewChat,
        ) {
            BrewDialogContent {
                Text(
                    stringResource(R.string.agent_always_allow_hint),
                    color = BrewMuted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
                Spacer(Modifier.height(10.dp))
                if (allowedTools.isEmpty()) {
                    Text(
                        stringResource(R.string.agent_always_allow_empty),
                        color = BrewMuted,
                        fontSize = 13.sp,
                    )
                } else {
                    allowedTools.forEach { name ->
                        val label = runCatching {
                            ToolRegistry.toolList.firstOrNull { it.name == name }?.displayName(ctx) ?: name
                        }.getOrDefault(name)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = label,
                                color = BrewTextBright,
                                fontSize = 13.sp,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                ApprovedToolMemory.remove(name)
                                allowedTools = ApprovedToolMemory.list()
                                Toast.makeText(
                                    ctx,
                                    ctx.getString(R.string.agent_always_allow_revoked),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }) {
                                Text(
                                    text = stringResource(R.string.agent_always_allow_revoke),
                                    color = BrewRed,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            }
            BrewDialogActions {
                if (allowedTools.isNotEmpty()) {
                    BrewDialogButton(
                        text = stringResource(R.string.agent_always_allow_clear),
                        onClick = {
                            ApprovedToolMemory.clear()
                            allowedTools = emptyList()
                            Toast.makeText(
                                ctx,
                                ctx.getString(R.string.agent_always_allow_cleared),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                        color = BrewRed,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                BrewDialogButton(
                    text = stringResource(R.string.agent_longterm_close),
                    onClick = { showAlwaysAllow = false },
                    color = BrewChat,
                )
            }
        }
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
                        showClearConfirm = false
                        // 2026-12-17 补门禁：生成中清空会话记忆会与正在写入的事件流打架，
                        // 与「清空对话」同一口径 —— 正在生成时拒绝并如实告知
                        if (ChatStateHolder.isGenerating()) {
                            Toast.makeText(
                                ctx,
                                ctx.getString(R.string.agent_memory_clear_blocked_generating),
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            AgentSessionManager.clearAll(ctx)
                            Toast.makeText(
                                ctx,
                                ctx.getString(R.string.agent_memory_cleared),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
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
                    stringResource(R.string.agent_longterm_clear_confirm, factCount, lessonCount),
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
                        LongTermMemoryManager.clear(ctx)
                        factCount = 0
                        lessonCount = 0
                        showLongClearConfirm = false
                        Toast.makeText(ctx, ctx.getString(R.string.agent_longterm_cleared), Toast.LENGTH_SHORT).show()
                    },
                    color = BrewRed,
                )
            }
        }
    }
}

/** 区块标题 + 边界说明（会话记忆 / 长期记忆 / 总是允许的工具） */
@Composable
private fun SectionHeader(title: String, subtitle: String) {
    Text(
        text = title,
        color = BrewTextBright,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
    )
    Spacer(Modifier.height(4.dp))
    Text(
        text = subtitle,
        color = BrewMuted,
        fontSize = 11.sp,
        lineHeight = 16.sp,
    )
}

/** 开关卡片（会话记忆 / 长期记忆共用） */
@Composable
private fun SwitchCard(
    title: String,
    hint: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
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
                text = title,
                color = BrewTextBright,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = hint,
                color = BrewMuted,
                fontSize = 11.sp,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedTrackColor = BrewChat,
                uncheckedTrackColor = BrewPanelHi,
                checkedThumbColor = BrewBg,
                uncheckedThumbColor = BrewMuted,
            ),
        )
    }
}
