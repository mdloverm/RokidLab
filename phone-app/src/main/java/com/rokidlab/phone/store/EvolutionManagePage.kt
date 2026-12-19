package com.rokidlab.phone.store

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.EvolutionCenter
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewCompactButton
import com.rokidlab.phone.design.BrewDialog
import com.rokidlab.phone.design.BrewDialogActions
import com.rokidlab.phone.design.BrewDialogButton
import com.rokidlab.phone.design.BrewDialogContent
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewTextBright
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ===== 能力进化（自我进化可观测面板）=====
// 聚合自动技能 / 自动工具 / 工作流模板 / 提示词追加段 + 版本链 + 质量分 + 提示词提案；
// 支持手动回滚到旧版本、删除自动产物。数据层见 EvolutionCenter（只读聚合 + 显式用户动作）。
@Composable
internal fun EvolutionManagePage(
    app: LabApplication,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var snap by remember { mutableStateOf(EvolutionCenter.snapshot(ctx)) }
    var deleteTarget by remember { mutableStateOf<EvolutionCenter.CapabilityView?>(null) }
    fun refresh() {
        snap = EvolutionCenter.snapshot(ctx)
    }

    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BrewBg)
                .padding(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.evolution_manage_title),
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
                text = stringResource(R.string.evolution_manage_hint),
                color = BrewMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(
                    R.string.evolution_summary,
                    snap.autoSkillCount,
                    snap.autoToolCount,
                    snap.workflowCount,
                    snap.promptCount,
                ),
                color = BrewMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                SectionLabel(stringResource(R.string.evolution_section_capabilities))
                if (snap.capabilities.isEmpty()) {
                    EmptyHint(stringResource(R.string.evolution_empty))
                }
                snap.capabilities.forEach { cap ->
                    CapabilityCard(
                        cap = cap,
                        onRollback = { v ->
                            scope.launch {
                                val msg = withContext(Dispatchers.IO) {
                                    EvolutionCenter.rollback(ctx, cap.key, v)
                                }
                                refresh()
                                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDelete = { deleteTarget = cap },
                    )
                    Spacer(Modifier.height(10.dp))
                }

                Spacer(Modifier.height(6.dp))
                SectionLabel(stringResource(R.string.evolution_section_signatures))
                if (snap.signatures.isEmpty()) {
                    EmptyHint(stringResource(R.string.evolution_section_signatures_empty))
                }
                snap.signatures.take(8).forEach { sig ->
                    Text(
                        text = stringResource(
                            R.string.evolution_signature_line,
                            sig.signature,
                            sig.avg,
                            sig.count,
                            sig.last,
                        ),
                        color = BrewMuted,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(BrewPanel)
                            .border(1.dp, BrewBorder, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                }

                Spacer(Modifier.height(6.dp))
                SectionLabel(stringResource(R.string.evolution_section_patches))
                if (snap.patches.isEmpty()) {
                    EmptyHint(stringResource(R.string.evolution_section_patches_empty))
                }
                snap.patches.take(10).forEach { p ->
                    val status = if (p.status == "applied") {
                        stringResource(R.string.evolution_patch_applied)
                    } else {
                        stringResource(R.string.evolution_patch_rejected)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(BrewPanel)
                            .border(1.dp, BrewBorder, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = p.addition,
                            color = BrewTextBright,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "$status · ${formatTime(p.ts)}",
                            color = BrewMuted,
                            fontSize = 10.sp,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    val target = deleteTarget
    if (target != null) {
        val isPrompt = target.kind == "prompt"
        BrewDialog(
            onDismiss = { deleteTarget = null },
            title = stringResource(
                if (isPrompt) R.string.evolution_clear_confirm_title else R.string.evolution_delete_confirm_title
            ),
            iconVector = Icons.Filled.Bolt,
            color = BrewRed,
        ) {
            BrewDialogContent {
                Text(
                    stringResource(
                        if (isPrompt) R.string.evolution_clear_confirm else R.string.evolution_delete_confirm,
                        target.name,
                    ),
                    color = BrewMuted,
                    fontSize = 14.sp,
                )
            }
            BrewDialogActions {
                BrewDialogButton(
                    text = stringResource(R.string.chat_key_dialog_cancel),
                    onClick = { deleteTarget = null },
                    color = BrewMuted,
                )
                Spacer(Modifier.width(8.dp))
                BrewDialogButton(
                    text = stringResource(R.string.confirm),
                    onClick = {
                        val key = target.key
                        deleteTarget = null
                        scope.launch {
                            val msg = withContext(Dispatchers.IO) {
                                EvolutionCenter.delete(ctx, key)
                            }
                            refresh()
                            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    color = BrewRed,
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = BrewTextBright,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}

@Composable
private fun EmptyHint(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = BrewMuted,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun CapabilityCard(
    cap: EvolutionCenter.CapabilityView,
    onRollback: (Int) -> Unit,
    onDelete: () -> Unit,
) {
    val kindLabel = stringResource(
        when (cap.kind) {
            "skill" -> R.string.evolution_kind_skill
            "tool" -> R.string.evolution_kind_tool
            "workflow" -> R.string.evolution_kind_workflow
            else -> R.string.evolution_kind_prompt
        }
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(BrewPanel)
            .border(1.dp, BrewBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = cap.name,
                color = BrewTextBright,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = kindLabel, color = BrewChat, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }
        if (cap.summary.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = cap.summary,
                color = BrewMuted,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val quality = if (cap.sampleCount > 0) {
                stringResource(R.string.evolution_quality_avg, cap.avgScore, cap.sampleCount)
            } else {
                stringResource(R.string.evolution_quality_none)
            }
            val hitsPart = if (cap.hits > 0) " · " + stringResource(R.string.evolution_hits, cap.hits) else ""
            Text(
                text = quality + hitsPart,
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f),
            )
            if (cap.deletable) {
                BrewCompactButton(
                    text = stringResource(
                        if (cap.kind == "prompt") R.string.evolution_clear else R.string.evolution_delete
                    ),
                    onClick = onDelete,
                    color = BrewRed,
                )
            }
        }
        cap.versions.forEach { v ->
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "v${v.v}" + when {
                            v.current -> " · " + stringResource(R.string.evolution_version_current)
                            v.sameAsCurrent -> " · " + stringResource(R.string.evolution_version_same)
                            else -> ""
                        },
                        color = if (v.current) BrewChat else BrewMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "${formatTime(v.ts)} · ${v.note}",
                        color = BrewMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!v.current && !v.sameAsCurrent) {
                    BrewCompactButton(
                        text = stringResource(R.string.evolution_version_rollback),
                        onClick = { onRollback(v.v) },
                        color = BrewChat,
                    )
                }
            }
        }
    }
}

private fun formatTime(ts: Long): String {
    if (ts <= 0L) return "-"
    return runCatching {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))
    }.getOrDefault("-")
}
