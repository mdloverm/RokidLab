package com.rokidlab.phone.store

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.LongTermMemoryManager
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewTextBright
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 长期记忆管理（方案 §4.3.3a；2026-12-17 记忆边界收口重做）。
 *
 * ★ 为什么这是一个**信任基建**而不是一个便利功能：长期记忆是"乐奇替用户记住的事"，
 *   而在此之前用户**看不见它记了什么、改不了记错的内容、也删不掉单条**。
 *   一个无法核对与纠正的记忆系统，用户只敢关掉它 —— 那等于这个能力白做。
 *
 * 三条能力对应三种用户诉求：
 *  - **看**（列表）："它到底记了我什么？" —— 事实与经验教训**分两组**看；
 *  - **改**（编辑单条）："我不喜欢周杰伦了" —— 仅事实可改（教训是框架自动产的模板文案，
 *    改它没有意义，但可以删）；
 *  - **删**（单条删除 + 清空）："这条不该被记住"（清空在 `AgentSectionPage` 上）。
 *
 * ★ 2026-12-17 两个修正：
 *  1. **按真实行 id 定位**（[LongTermMemoryManager.MemoryEntry.id]）而不是"全局编号"：
 *     之前列表只显示事实但编号取自「事实+教训混排位置」，教训一增删编号就漂移，
 *     界面上还会**断号**（1、2、4…）。现在序号在各自分组内 1..n 连续，操作按 id 走。
 *  2. **教训可见**：之前教训（AI 因工具失败自动攒的）完全不可见、不可删，是记忆里
 *     最"黑箱"的一块。现在单列一组，标出来源与时间，可逐条删。
 *  3. 每条标**来源**（手动 / 对话中记住 / 工具失败自动记录 / 较早记录）—— 让用户理解
 *     "它为什么记住了这个"，对应大厂 memory 的"可解释"要求。
 *
 * ⚠️ 列表读取走 IO 线程：SQLite 读是阻塞调用，直接在组合里读会把主线程卡在
 *    "打开数据库 + 惰性清理过期条目"上。
 */
@Composable
internal fun MemoryManageDialog(
    onDismiss: () -> Unit,
    /** 记忆被增删改后回调，让调用方刷新"已记住 N 条" */
    onChanged: () -> Unit,
) {
    val ctx = LocalContext.current
    var facts by remember { mutableStateOf<List<LongTermMemoryManager.MemoryEntry>>(emptyList()) }
    var lessons by remember { mutableStateOf<List<LongTermMemoryManager.MemoryEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    /** 分组 id → 分组名（展示"这条记忆属于哪个分组的共享记忆"；空串 = 账户级不显示） */
    var groupNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    /** 正在编辑的记忆行 id（数据库主键）；0 = 不在编辑态 */
    var editingId by remember { mutableLongStateOf(0L) }
    var draft by remember { mutableStateOf("") }
    /** 自增即触发重新读库（增删改之后） */
    var refresh by remember { mutableIntStateOf(0) }
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }

    LaunchedEffect(refresh) {
        loading = true
        // 分组名快照在主线程取（Compose 快照状态），再进 IO 读库
        groupNames = runCatching {
            ChatStateHolder.groups.associate { it.id to it.name }
        }.getOrDefault(emptyMap())
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                LongTermMemoryManager.entries(ctx, LongTermMemoryManager.KIND_FACT) to
                    LongTermMemoryManager.entries(ctx, LongTermMemoryManager.KIND_LESSON)
            }.getOrNull()
        }
        facts = loaded?.first ?: emptyList()
        lessons = loaded?.second ?: emptyList()
        loading = false
    }

    @Composable
    fun sourceLabel(source: String): String = when (source) {
        LongTermMemoryManager.SOURCE_USER -> stringResource(R.string.agent_longterm_source_user)
        LongTermMemoryManager.SOURCE_AI -> stringResource(R.string.agent_longterm_source_ai)
        LongTermMemoryManager.SOURCE_TOOL_FAILURE -> stringResource(R.string.agent_longterm_source_tool)
        else -> stringResource(R.string.agent_longterm_source_unknown)
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BrewPanel)
                .border(1.dp, BrewBorder, RoundedCornerShape(16.dp))
                .padding(18.dp),
        ) {
            Text(
                text = stringResource(R.string.agent_longterm_manage_title),
                color = BrewTextBright,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.agent_longterm_manage_hint),
                color = BrewMuted,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
            Spacer(Modifier.height(12.dp))

            when {
                loading -> Text(
                    text = stringResource(R.string.agent_longterm_manage_loading),
                    color = BrewMuted,
                    fontSize = 12.sp,
                )

                facts.isEmpty() && lessons.isEmpty() -> Text(
                    text = stringResource(R.string.agent_longterm_manage_empty),
                    color = BrewMuted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )

                else -> LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    if (facts.isNotEmpty()) {
                        item(key = "section_fact") {
                            SectionHeader(stringResource(R.string.agent_longterm_fact_section))
                        }
                        items(facts, key = { "f${it.id}" }) { entry ->
                            Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                if (editingId == entry.id) {
                                    OutlinedTextField(
                                        value = draft,
                                        onValueChange = { draft = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        textStyle = TextStyle(fontSize = 13.sp),
                                        maxLines = 4,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        TextButton(onClick = { editingId = 0L }) {
                                            Text(
                                                text = stringResource(R.string.chat_key_dialog_cancel),
                                                color = BrewMuted,
                                                fontSize = 12.sp,
                                            )
                                        }
                                        TextButton(onClick = {
                                            // 改不动时（空内容 / 与另一条完全重复）如实说，不假装成功
                                            if (LongTermMemoryManager.updateById(ctx, entry.id, draft)) {
                                                Toast.makeText(
                                                    ctx,
                                                    ctx.getString(R.string.agent_longterm_updated),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                                editingId = 0L
                                                refresh++
                                                onChanged()
                                            } else {
                                                Toast.makeText(
                                                    ctx,
                                                    ctx.getString(R.string.agent_longterm_update_failed),
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }) {
                                            Text(
                                                text = stringResource(R.string.agent_longterm_save),
                                                color = BrewChat,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                        }
                                    }
                                } else {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        // 序号在该分组内连续（1..n），不随教训增删断号
                                        Text(
                                            text = "${entry.index}. ${entry.content}",
                                            color = BrewTextBright,
                                            fontSize = 13.sp,
                                            lineHeight = 18.sp,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Icon(
                                            imageVector = Icons.Filled.Edit,
                                            contentDescription = stringResource(R.string.agent_longterm_item_edit),
                                            tint = BrewChat,
                                            modifier = Modifier
                                                .size(18.dp)
                                                .clickable {
                                                    editingId = entry.id
                                                    draft = entry.content
                                                },
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Icon(
                                            imageVector = Icons.Filled.Delete,
                                            contentDescription = stringResource(R.string.agent_longterm_item_delete),
                                            tint = BrewRed,
                                            modifier = Modifier
                                                .size(18.dp)
                                                .clickable {
                                                    // 按真实行 id 删，不依赖会漂移的编号
                                                    if (LongTermMemoryManager.removeById(ctx, entry.id)) {
                                                        Toast.makeText(
                                                            ctx,
                                                            ctx.getString(R.string.agent_longterm_deleted),
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                        if (editingId == entry.id) editingId = 0L
                                                        refresh++
                                                        onChanged()
                                                    }
                                                },
                                        )
                                    }
                                    SourceLine(
                                        text = stringResource(
                                            R.string.agent_longterm_source_label,
                                            sourceLabel(entry.source),
                                        ) + " · " + dateFmt.format(Date(entry.createdAt)),
                                    )
                                    // 分组归属标签（2026-12-17 分组作用域）：只在分组共享记忆上显示，
                                    // 账户级记忆不标（默认、大多数条目都是账户级，标了反而是噪音）
                                    if (entry.groupId.isNotEmpty()) {
                                        SourceLine(
                                            text = stringResource(
                                                R.string.agent_longterm_group_label,
                                                groupNames[entry.groupId] ?: entry.groupId,
                                            ),
                                        )
                                    }
                                }
                                HorizontalDivider(
                                    color = BrewBorder.copy(alpha = 0.4f),
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    }
                    if (lessons.isNotEmpty()) {
                        item(key = "section_lesson") {
                            SectionHeader(stringResource(R.string.agent_longterm_lesson_section))
                        }
                        items(lessons, key = { "l${it.id}" }) { entry ->
                            Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "· ${entry.content}",
                                        color = BrewTextBright,
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        modifier = Modifier.weight(1f),
                                    )
                                    // 教训是框架按模板自动生成的，不提供编辑（改了也只是措辞），
                                    // 但必须**可删** —— 误沉淀/过时的教训要能清掉
                                    Icon(
                                        imageVector = Icons.Filled.Delete,
                                        contentDescription = stringResource(R.string.agent_longterm_item_delete),
                                        tint = BrewRed,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .clickable {
                                                if (LongTermMemoryManager.removeById(ctx, entry.id)) {
                                                    Toast.makeText(
                                                        ctx,
                                                        ctx.getString(R.string.agent_longterm_deleted),
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                    refresh++
                                                    onChanged()
                                                }
                                            },
                                    )
                                }
                                SourceLine(
                                    text = stringResource(
                                        R.string.agent_longterm_source_label,
                                        sourceLabel(entry.source),
                                    ) + " · " + dateFmt.format(Date(entry.createdAt)),
                                )
                                HorizontalDivider(
                                    color = BrewBorder.copy(alpha = 0.4f),
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = stringResource(R.string.agent_longterm_close),
                        color = BrewChat,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

/** 分组小标题（事实与偏好 / 经验教训） */
@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        color = BrewChat,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
    )
}

/** 来源 + 日期（解释"为什么记住/什么时候记住"） */
@Composable
private fun SourceLine(text: String) {
    Text(
        text = text,
        color = BrewMuted,
        fontSize = 10.sp,
        lineHeight = 14.sp,
    )
}
