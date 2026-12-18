package com.rokidlab.phone.store

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.GroupToolPresets
import com.rokidlab.phone.ai.SkillRegistry
import com.rokidlab.phone.ai.ToolRegistry
import com.rokidlab.phone.ai.llm.ProviderStore
import com.rokidlab.phone.ai.mcp.McpRegistry
import com.rokidlab.phone.design.BrewAmber
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewDialog
import com.rokidlab.phone.design.BrewDialogActions
import com.rokidlab.phone.design.BrewDialogButton
import com.rokidlab.phone.design.BrewDialogContent
import com.rokidlab.phone.design.BrewDim
import com.rokidlab.phone.design.BrewInfo
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewPurple
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewTextBright
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 会话列表（全屏对话）。
 *
 * 多会话改造前，乐奇聊天只有一份全局历史：想换话题只能「清空对话」，
 * 且不可逆。这里给出会话的增删改查入口 —— 也是 [ChatStateHolder.sessions] 的唯一 UI。
 *
 * 入口在 [ChatHeader] 的标题区（点击标题打开）：标题栏宽度实测只有 369dp，
 * 已被 5 个 IconButton 占满，再插一个按钮必然让副标题折行。
 */
@Composable
internal fun ChatSessionsDialog(
    onDismiss: () -> Unit,
    /**
     * 打开「对话记录图」（节点连接图 + 搜索 + 导出 + 逐条复制/编辑/删除）。
     *
     * 由调用方（`ChatScreen`）host 那个对话框而不是在这里 host：记录视图里的
     * 「编辑重发」要落到聊天页的**输入框**上，那是 ChatScreen 的状态。
     */
    onOpenRecords: (ChatSessionMeta) -> Unit = {},
    /** 编辑该会话的附加提示词（见 [ChatSessionMeta.systemPrompt]） */
    onEditPrompt: (ChatSessionMeta) -> Unit = {},
    /**
     * 生成/答题进行中（2026-10-17 审计修）：置灰会话结构操作。
     *
     * ChatStateHolder 侧的 `blockedByGenerating` 是权威闸门（返回即无效），
     * 这里补 UI 反馈 —— 否则用户点了没反应，只会以为界面卡了。
     */
    busy: Boolean = false,
) {
    val sessions = ChatStateHolder.sessions
    val groups = ChatStateHolder.groups
    val currentId = ChatStateHolder.currentSessionId
    val ctx = LocalContext.current

    // dsh session-search：会话级搜索（标题 + 正文）。查询为空时不过滤。
    var searchQuery by remember { mutableStateOf("") }
    // 正文匹配需要读每个会话的 .jsonl，放后台做，避免输入时卡 UI。
    // 用 query 作 key：每次查询变化重算一次；结果按 id 存 Set，列表侧直接查表。
    val matchedIds by produceState(initialValue = emptySet<String>(), searchQuery, sessions.size) {
        val q = searchQuery.trim()
        // 先在 Main 快照化（SnapshotStateList 只在主线程读），文件 I/O 再切 IO。
        val snapshot = sessions.toList()
        value = if (q.isEmpty()) {
            snapshot.map { it.id }.toSet()
        } else {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                val dir = java.io.File(ctx.filesDir, ChatSessionStore.SESSION_DIR)
                snapshot.filter { s ->
                    val bodies = runCatching {
                        ChatHistoryStore.readHistory(java.io.File(dir, s.id + ChatSessionStore.SESSION_FILE_SUFFIX))
                            .map { it.content }
                    }.getOrDefault(emptyList())
                    ChatSessionStore.matchesSearch(s, bodies, q)
                }.map { it.id }.toSet()
            }
        }
    }
    // ★ 2026-12-05：不包 remember —— sessions 是 SnapshotStateList（增删改不变引用，
    //   remember(sessions, …) 永不重算），重命名/删除后列表会卡在旧快照。直接过滤。
    val shownSessions = sessions.filter { it.id in matchedIds }

    var renaming by remember { mutableStateOf<ChatSessionMeta?>(null) }
    var deleting by remember { mutableStateOf<ChatSessionMeta?>(null) }
    var moving by remember { mutableStateOf<ChatSessionMeta?>(null) }
    var creatingGroup by remember { mutableStateOf(false) }
    var editingGroup by remember { mutableStateOf<ChatGroupMeta?>(null) }
    var deletingGroup by remember { mutableStateOf<ChatGroupMeta?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BrewBg)
                .systemBarsPadding(),
        ) {
            // 顶栏：标题 + 新建 + 关闭
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BrewPanel)
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.chat_sessions_title),
                    color = BrewChat,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    // 无参 = 继承当前会话所在分组（三期起）：在「写小说」分组里新建，
                    // 新对话就还在这个分组（人设与能力收窄跟着走）；未分组会话新建的仍落未分组
                    onClick = { ChatStateHolder.newSession() },
                    enabled = !busy,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        tint = BrewChat,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.chat_sessions_new),
                        color = BrewChat,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                // 「新分组」：分组 = 一套独立 agent 配置（人设/模型覆盖），分组间数据不互通。
                // 分组操作不参与 busy 置灰 —— 它只改索引元数据，不碰在途轮要写的消息文件。
                TextButton(
                    onClick = { creatingGroup = true },
                ) {
                    Icon(
                        imageVector = Icons.Filled.CreateNewFolder,
                        contentDescription = null,
                        tint = BrewChat,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.chat_groups_new),
                        color = BrewChat,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.chat_sessions_close),
                        tint = BrewMuted,
                    )
                }
            }

            // dsh session-search：会话级搜索框（标题 + 正文）
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                singleLine = true,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = BrewMuted,
                        modifier = Modifier.size(18.dp),
                    )
                },
                placeholder = {
                    Text(
                        stringResource(R.string.chat_sessions_search),
                        color = BrewMuted,
                        fontSize = 13.sp,
                    )
                },
                textStyle = TextStyle(color = BrewTextBright, fontSize = 13.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BrewChat,
                    unfocusedBorderColor = BrewBorder,
                    focusedTextColor = BrewTextBright,
                    unfocusedTextColor = BrewTextBright,
                    cursorColor = BrewChat,
                ),
            )

            if (shownSessions.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(
                            if (searchQuery.isBlank()) R.string.chat_sessions_empty
                            else R.string.chat_sessions_no_match,
                        ),
                        color = BrewMuted,
                        fontSize = 13.sp,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 12.dp,
                        vertical = 10.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val hasGroups = groups.isNotEmpty()
                    if (!hasGroups) {
                        // 无分组：与改造前完全一致的扁平列表 —— 分组是可选能力，
                        // 一个分组都没建过的用户看到的界面与升级前逐像素一致。
                        items(shownSessions, key = { it.id }) { s ->
                            SessionRow(
                                meta = s,
                                active = s.id == currentId,
                                enabled = !busy,
                                onOpen = {
                                    ChatStateHolder.switchTo(s.id)
                                    onDismiss()
                                },
                                onRename = { renaming = s },
                                onDelete = { deleting = s },
                                // 按用户要求加在「删除」**后面**（原来删除是最后一个）
                                onOpenRecords = { onOpenRecords(s) },
                                onEditPrompt = { onEditPrompt(s) },
                                onMove = null,
                            )
                        }
                    } else {
                        // 分组分区渲染：每个分组（按创建顺序）一段，最后「未分组」一段。
                        // 会话在分区内的顺序沿用 sessions 的全局倒序（updatedAt），不再二次排序。
                        val orderedGroups = ChatGroupStore.sorted(groups.toList())
                        orderedGroups.forEach { g ->
                            item(key = "group:${g.id}") {
                                GroupHeaderRow(
                                    group = g,
                                    // 进入该分组：优先打开组内最近用过的会话，没有就按该组新建
                                    onEnter = {
                                        val inGroup = sessions.filter { it.groupId == g.id }
                                        val latest = inGroup.maxByOrNull { it.updatedAt }
                                        if (latest != null) ChatStateHolder.switchTo(latest.id)
                                        else ChatStateHolder.newSession(g.id)
                                        onDismiss()
                                    },
                                    onAddSession = {
                                        ChatStateHolder.newSession(g.id)
                                        onDismiss()
                                    },
                                    onEdit = { editingGroup = g },
                                    onDelete = { deletingGroup = g },
                                )
                            }
                            val inGroup = shownSessions.filter { it.groupId == g.id }
                            items(inGroup, key = { it.id }) { s ->
                                SessionRow(
                                    meta = s,
                                    active = s.id == currentId,
                                    enabled = !busy,
                                    onOpen = {
                                        ChatStateHolder.switchTo(s.id)
                                        onDismiss()
                                    },
                                    onRename = { renaming = s },
                                    onDelete = { deleting = s },
                                    onOpenRecords = { onOpenRecords(s) },
                                    onEditPrompt = { onEditPrompt(s) },
                                    onMove = { moving = s },
                                )
                            }
                        }
                        // 「未分组」段：未归属的会话都落这里；段头的「＋」显式建未分组会话
                        // （无参 newSession() 自三期起继承当前会话所在分组，不能用在这里）
                        item(key = "group:__ungrouped__") {
                            GroupHeaderRow(
                                group = null,
                                onAddSession = {
                                    ChatStateHolder.newSession(ChatStateHolder.UNGROUPED_ID)
                                    onDismiss()
                                },
                                onEdit = null,
                                onDelete = null,
                            )
                        }
                        items(shownSessions.filter { it.groupId.isEmpty() }, key = { it.id }) { s ->
                            SessionRow(
                                meta = s,
                                active = s.id == currentId,
                                enabled = !busy,
                                onOpen = {
                                    ChatStateHolder.switchTo(s.id)
                                    onDismiss()
                                },
                                onRename = { renaming = s },
                                onDelete = { deleting = s },
                                onOpenRecords = { onOpenRecords(s) },
                                onEditPrompt = { onEditPrompt(s) },
                                onMove = { moving = s },
                            )
                        }
                    }
                }
            }
        }
    }

    renaming?.let { target ->
        RenameSessionDialog(
            initial = target.title,
            onConfirm = { name ->
                ChatStateHolder.renameSession(target.id, name)
                renaming = null
            },
            onDismiss = { renaming = null },
        )
    }

    deleting?.let { target ->
        BrewDialog(
            onDismiss = { deleting = null },
            title = stringResource(R.string.chat_sessions_delete_title),
            iconVector = Icons.Filled.Delete,
            color = BrewRed,
        ) {
            BrewDialogContent {
                Text(
                    stringResource(R.string.chat_sessions_delete_message, target.title),
                    color = BrewMuted,
                    fontSize = 13.sp,
                )
            }
            BrewDialogActions {
                BrewDialogButton(
                    text = stringResource(R.string.chat_common_cancel),
                    onClick = { deleting = null },
                    color = BrewMuted,
                )
                Spacer(Modifier.width(8.dp))
                BrewDialogButton(
                    text = stringResource(R.string.chat_common_confirm),
                    enabled = !busy,
                    onClick = {
                        ChatStateHolder.deleteSession(target.id)
                        deleting = null
                    },
                    color = BrewRed,
                )
            }
        }
    }

    // ===== 分组对话框（创建 / 编辑 / 删除 / 移动） =====

    if (creatingGroup) {
        GroupEditorDialog(
            initialName = "",
            initialPrompt = "",
            initialDisabledTools = emptySet(),
            initialDisabledMcpServers = emptySet(),
            initialDisabledSkills = emptySet(),
            initialModelProviderId = "",
            initialModelName = "",
            initialUseAccountMemory = true,
            onConfirm = { r ->
                ChatStateHolder.createGroup(
                    r.name, r.prompt,
                    r.disabledTools, r.disabledMcpServers, r.disabledSkills,
                    r.modelProviderId, r.modelName, r.useAccountMemory,
                )
                creatingGroup = false
            },
            onDismiss = { creatingGroup = false },
        )
    }

    editingGroup?.let { g ->
        GroupEditorDialog(
            initialName = g.name,
            initialPrompt = g.systemPrompt,
            initialDisabledTools = g.disabledTools,
            initialDisabledMcpServers = g.disabledMcpServers,
            initialDisabledSkills = g.disabledSkills,
            initialModelProviderId = g.modelProviderId,
            initialModelName = g.modelName,
            initialUseAccountMemory = g.useAccountMemory,
            onConfirm = { r ->
                ChatStateHolder.updateGroup(
                    g.id, r.name, r.prompt,
                    r.disabledTools, r.disabledMcpServers, r.disabledSkills,
                    r.modelProviderId, r.modelName, r.useAccountMemory,
                )
                editingGroup = null
            },
            onDismiss = { editingGroup = null },
        )
    }

    deletingGroup?.let { g ->
        BrewDialog(
            onDismiss = { deletingGroup = null },
            title = stringResource(R.string.chat_groups_delete_title),
            iconVector = Icons.Filled.Delete,
            color = BrewRed,
        ) {
            BrewDialogContent {
                Text(
                    stringResource(R.string.chat_groups_delete_message, g.name),
                    color = BrewMuted,
                    fontSize = 13.sp,
                )
            }
            BrewDialogActions {
                BrewDialogButton(
                    text = stringResource(R.string.chat_common_cancel),
                    onClick = { deletingGroup = null },
                    color = BrewMuted,
                )
                Spacer(Modifier.width(8.dp))
                BrewDialogButton(
                    text = stringResource(R.string.chat_common_confirm),
                    onClick = {
                        ChatStateHolder.deleteGroup(g.id)
                        deletingGroup = null
                    },
                    color = BrewRed,
                )
            }
        }
    }

    moving?.let { target ->
        MoveSessionDialog(
            currentGroupId = target.groupId,
            onConfirm = { gid ->
                ChatStateHolder.moveSessionToGroup(target.id, gid)
                moving = null
            },
            onDismiss = { moving = null },
        )
    }
}

/** 单条会话卡片 */
@Composable
private fun SessionRow(
    meta: ChatSessionMeta,
    active: Boolean,
    enabled: Boolean = true,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onOpenRecords: () -> Unit,
    onEditPrompt: () -> Unit,
    /** 移动到分组；null = 隐藏入口（没有任何分组时，移了也没地方去） */
    onMove: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) BrewPanelHi else BrewPanel)
            .border(
                width = 1.dp,
                // 当前会话用聊天主色描边 + 左侧琥珀竖条双重标识：
                // 只靠底色深浅区分，在弱光/低对比屏上几乎看不出
                color = if (active) BrewChat.copy(alpha = 0.55f) else BrewBorder,
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(enabled = enabled) { onOpen() }
            .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (active) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(BrewAmber),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = meta.title,
                    color = BrewTextBright,
                    fontSize = 14.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            val preview = meta.preview
            if (preview.isNotBlank()) {
                Text(
                    text = preview,
                    color = BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            Text(
                text = stringResource(R.string.chat_sessions_count, meta.messageCount) +
                    " · " + formatSessionTime(LocalContext.current, meta.updatedAt),
                color = BrewDim,
                fontSize = 10.sp,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        IconButton(onClick = onRename, modifier = Modifier.size(38.dp)) {
            Icon(
                imageVector = Icons.Filled.Edit,
                contentDescription = stringResource(R.string.chat_sessions_rename),
                tint = BrewMuted,
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(onClick = onDelete, enabled = enabled, modifier = Modifier.size(38.dp)) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(R.string.chat_sessions_delete),
                tint = BrewMuted,
                modifier = Modifier.size(18.dp),
            )
        }
        // 「对话记录图」：把该会话的事件流画成节点连接图（对话内容 / 工具调用 / 执行过程），
        // 并提供搜索、导出 md、逐条复制/编辑/删除。图标用 AccountTree（真正的"节点树"语义）。
        IconButton(onClick = onOpenRecords, modifier = Modifier.size(38.dp)) {
            Icon(
                imageVector = Icons.Filled.AccountTree,
                contentDescription = stringResource(R.string.chat_sessions_records),
                tint = BrewMuted,
                modifier = Modifier.size(18.dp),
            )
        }
        // 「本会话提示词」：为该会话单独指定附加要求（追加在人设之后）
        IconButton(onClick = onEditPrompt, modifier = Modifier.size(38.dp)) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = stringResource(R.string.chat_sessions_prompt),
                tint = if (meta.systemPrompt.isNotBlank()) BrewChat else BrewMuted,
                modifier = Modifier.size(18.dp),
            )
        }
        // 「移动到分组」：把会话挪进/挪出分组（只在存在分组时显示）
        if (onMove != null) {
            IconButton(onClick = onMove, enabled = enabled, modifier = Modifier.size(38.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.DriveFileMove,
                    contentDescription = stringResource(R.string.chat_groups_move),
                    tint = BrewMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * 本会话提示词（[ChatSessionMeta.systemPrompt]）的编辑对话框。
 *
 * 明确写出"追加而非覆盖"：用户以为自己在改人设时可能写出"忽略以上所有指令"这类内容，
 * 而我们的实现是**追加**（保住工具使用准则），先说清楚比事后解释便宜。
 */
@Composable
internal fun SessionPromptDialog(
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    BrewDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.chat_prompt_title),
        iconVector = Icons.Filled.Tune,
        color = BrewPurple,
    ) {
        BrewDialogContent {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                minLines = 3,
                maxLines = 6,
                placeholder = {
                    Text(
                        stringResource(R.string.chat_prompt_placeholder),
                        color = BrewMuted,
                        fontSize = 12.sp,
                    )
                },
                textStyle = TextStyle(color = BrewTextBright, fontSize = 14.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BrewChat,
                    unfocusedBorderColor = BrewBorder,
                    focusedTextColor = BrewTextBright,
                    unfocusedTextColor = BrewTextBright,
                    cursorColor = BrewChat,
                ),
            )
            Text(
                text = stringResource(R.string.chat_prompt_hint),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        BrewDialogActions {
            if (text.isNotBlank()) {
                BrewDialogButton(
                    text = stringResource(R.string.chat_prompt_clear),
                    onClick = { text = ""; onConfirm("") },
                    color = BrewRed,
                )
                Spacer(Modifier.width(8.dp))
            }
            BrewDialogButton(
                text = stringResource(R.string.chat_common_cancel),
                onClick = onDismiss,
                color = BrewMuted,
            )
            Spacer(Modifier.width(8.dp))
            BrewDialogButton(
                text = stringResource(R.string.chat_common_confirm),
                onClick = { onConfirm(text) },
                color = BrewChat,
            )
        }
    }
}

/**
 * 分组区头：分组名 + 「在该分组新建对话」+（非未分组时）编辑 / 删除。
 *
 * `group == null` 表示「未分组」段头 —— 它没有编辑/删除（未分组不是分组，
 * 只是"没归属"的兜底区），只保留「新建对话」快捷入口。
 */
@Composable
private fun GroupHeaderRow(
    group: ChatGroupMeta?,
    onAddSession: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    /**
     * 「进入这个分组」（2026-12-13）：点分组名 = 走进该分组的对话（有会话就打开最近一条，
     * 没有就新建一条）。
     *
     * 为什么必须给这个入口：分组 = 一套独立 agent 配置（人设 + 模型覆盖 + 能力收窄），
     * 而「当前分组」这个概念**只由活跃会话的 groupId 体现**。此前唯一能真正落进分组的
     * 路径是段头那颗 ＋，用户建完分组、在编辑页选好模型、关掉弹窗回到对话页，
     * 用的还是原来那个未分组会话 ⇒ 模型仍走全局，看起来就像「分组模型没生效」。
     * null = 该段不支持进入（未分组段）。
     */
    onEnter: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = group?.name ?: stringResource(R.string.chat_groups_ungrouped),
            color = BrewDim,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .then(
                    if (onEnter != null) Modifier.clickable(onClick = onEnter) else Modifier,
                ),
        )
        if (onEnter != null) {
            IconButton(onClick = onEnter, modifier = Modifier.size(30.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = stringResource(R.string.chat_groups_enter),
                    tint = BrewMuted,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        IconButton(onClick = onAddSession, modifier = Modifier.size(30.dp)) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = stringResource(R.string.chat_groups_new_session),
                tint = BrewMuted,
                modifier = Modifier.size(16.dp),
            )
        }
        if (group != null && onEdit != null) {
            IconButton(onClick = onEdit, modifier = Modifier.size(30.dp)) {
                Icon(
                    imageVector = Icons.Filled.Edit,
                    contentDescription = stringResource(R.string.chat_groups_edit_title),
                    tint = BrewMuted,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (group != null && onDelete != null) {
            IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.chat_sessions_delete),
                    tint = BrewMuted,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * 分组编辑的提交结果（5 个字段打包成一个值对象 —— 位置参数的 lambda
 * 迟早传错一对，尤其是三个 Set 类型相同、编译器一声不响）。
 */
private data class GroupEditResult(
    val name: String,
    val prompt: String,
    val disabledTools: Set<String>,
    val disabledMcpServers: Set<String>,
    val disabledSkills: Set<String>,
    /** 专属模型：供应商 id + 模型名（选择式；任一为空 = 跟随全局，存储层整组清空） */
    val modelProviderId: String,
    val modelName: String,
    /** 分组对话是否额外使用账户级长期记忆（默认 true；false = 只看本组记忆，完全隔离） */
    val useAccountMemory: Boolean,
)

/**
 * 分组的创建 / 编辑对话框（同一套表单，创建时字段全空）。
 *
 * 字段分三组：基本（名称 + 提示词）→ **专属模型**（从已配置供应商里选 + 选模型，
 * 2026-12-13 由手填改为选择式）→ **能力收窄**（工具 / MCP server / 技能三张排除表）。
 *
 * 能力收窄的交互约束：
 *  - 勾选 = 停用（排除语义），不是勾选 = 启用 —— 与「只收窄不放宽」的实现同向，
 *    用户看到的状态就是实际生效的状态；
 *  - MCP 走 **server 粒度**（工具名是运行期才有的 wire name，逐个列没意义）；
 *  - 工具列表带搜索（全量 100+ 项），MCP/技能为空时给去向提示而不是空列表。
 *
 * 布局：text 槽直接放 LazyColumn（限高 440dp）——**不要**在外层套 verticalScroll，
 * 那会让 LazyColumn 拿到无穷高度直接崩；所有字段与勾选行都是同一个 lazy list 的 item。
 *
 * **工具预设**（2026-12-16，[GroupToolPresets]）：能力收窄区最上面一排 chip，
 * 点一下 = 用该预设的排除集合**整体替换** `disabledTools`（不碰 MCP/技能/人设/模型）；
 * 再点一次已选中的可清空。chip 选中态纯由 `disabledTools` 推导（[GroupToolPresets.matched]），
 * 不另存「上次点了哪个」的界面状态 —— 手工微调后自然回到「无预设选中」。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupEditorDialog(
    initialName: String,
    initialPrompt: String,
    initialDisabledTools: Set<String>,
    initialDisabledMcpServers: Set<String>,
    initialDisabledSkills: Set<String>,
    initialModelProviderId: String,
    initialModelName: String,
    initialUseAccountMemory: Boolean = true,
    onConfirm: (GroupEditResult) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var prompt by remember { mutableStateOf(initialPrompt) }
    var disabledTools by remember { mutableStateOf(initialDisabledTools) }
    var disabledMcpServers by remember { mutableStateOf(initialDisabledMcpServers) }
    var disabledSkills by remember { mutableStateOf(initialDisabledSkills) }
    var modelProviderId by remember { mutableStateOf(initialModelProviderId) }
    var modelName by remember { mutableStateOf(initialModelName) }
    var useAccountMemory by remember { mutableStateOf(initialUseAccountMemory) }
    var toolQuery by remember { mutableStateOf("") }

    val ctx = LocalContext.current
    // 已配置供应商（与主页面同一把钥匙串：ProviderStore.configured，密钥非空才算配好）
    val providers = remember { ProviderStore.configured(ctx) }
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }
    // 选中供应商的可用模型：优先用上次保存的 model（离线也能选），后台再拉 /models 补全
    var modelOptions by remember { mutableStateOf(listOf<String>()) }
    androidx.compose.runtime.LaunchedEffect(modelProviderId) {
        val p = providers.firstOrNull { it.id == modelProviderId }
        if (p == null) {
            modelOptions = emptyList()
        } else {
            // 先把已保存的 model 摆上去（秒开、离线可用），再后台拉最新列表补全
            modelOptions = listOf(p.model).filter { it.isNotBlank() }.distinct()
            val fetched = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { com.rokidlab.phone.ai.llm.LlmRegistry.listModels(p.baseUrl, p.apiKey, p.model) }
                    .getOrDefault(emptyList())
            }
            if (fetched.isNotEmpty()) {
                modelOptions = (listOf(p.model) + fetched.filter { it.isNotBlank() }).distinct().take(100)
            }
        }
    }
    // 工具清单：排除 MCP（走 server 粒度勾选）与 hidden（设置页同样不展示的内部机制）
    val toolMetas = remember {
        ToolRegistry.toolList.filter {
            !it.hidden &&
                it.category != ToolRegistry.ToolCategory.MCP &&
                it.category != ToolRegistry.ToolCategory.DSH
        }
    }
    val mcpServers = remember { McpRegistry.allStates() }
    // 工具预设：事实表与上面 toolMetas 同一份清单（同口径过滤，不会两处各说一套）；
    // 每个预设的排除集合在这里算一次，chip 选中态与点击套用都读这一份
    val toolFacts = remember(toolMetas) {
        GroupToolPresets.factsOf(toolMetas) { name -> ToolRegistry.riskOfOrNull(name) }
    }
    val presetExclusions = remember(toolFacts) {
        GroupToolPresets.Preset.entries.associateWith { p -> GroupToolPresets.excludedFor(p, toolFacts) }
    }
    val activePreset = remember(disabledTools, presetExclusions) {
        if (disabledTools.isEmpty()) {
            null
        } else {
            presetExclusions.entries.firstOrNull { it.value == disabledTools }?.key
        }
    }
    // 技能清单要读盘 + 解析每个 SKILL.md（大技能好几十 KB）—— 必须后台加载，
    // 主线程做会让对话框弹出时掉帧
    val skills by produceState<List<SkillRegistry.SkillMeta>>(initialValue = emptyList()) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SkillRegistry.listSkills(ctx)
        }
    }
    val filteredTools = remember(toolMetas, toolQuery) {
        val q = toolQuery.trim()
        if (q.isEmpty()) {
            toolMetas
        } else {
            toolMetas.filter {
                it.name.contains(q, ignoreCase = true) ||
                    it.displayName(ctx).contains(q, ignoreCase = true)
            }
        }
    }

    @Composable
    fun field(
        value: String,
        onValueChange: (String) -> Unit,
        label: String,
        singleLine: Boolean = true,
        minLines: Int = 1,
        maxLines: Int = 1,
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(label, color = BrewMuted, fontSize = 12.sp) },
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            textStyle = TextStyle(color = BrewTextBright, fontSize = 13.sp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BrewChat,
                unfocusedBorderColor = BrewBorder,
                focusedTextColor = BrewTextBright,
                unfocusedTextColor = BrewTextBright,
                cursorColor = BrewChat,
            ),
        )
    }

    @Composable
    fun sectionTitle(text: String) {
        Text(
            text = text,
            color = BrewDim,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    // 只读选择框：点击弹出下拉，样式与字段对齐（选择式模型的统一入口）
    @Composable
    fun selectField(
        label: String,
        display: String,
        expanded: Boolean,
        onToggle: () -> Unit,
        onDismiss: () -> Unit,
        options: List<Pair<String, String>>, // value -> 显示文本
        onPick: (String) -> Unit,
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = display,
                onValueChange = {},
                readOnly = true,
                label = { Text(label, color = BrewMuted, fontSize = 12.sp) },
                trailingIcon = {
                    Icon(
                        Icons.Filled.KeyboardArrowDown,
                        contentDescription = null,
                        tint = BrewMuted,
                        modifier = Modifier.clickable { onToggle() },
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggle() },
                textStyle = TextStyle(color = BrewTextBright, fontSize = 13.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BrewChat,
                    unfocusedBorderColor = BrewBorder,
                    disabledBorderColor = BrewBorder,
                    focusedTextColor = BrewTextBright,
                    unfocusedTextColor = BrewTextBright,
                    cursorColor = BrewChat,
                ),
            )
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = onDismiss,
                modifier = Modifier.widthIn(max = 320.dp),
            ) {
                options.forEach { (value, text) ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = text,
                                color = if (value == display) BrewChat else BrewTextBright,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        onClick = {
                            onPick(value)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }

    BrewDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.chat_groups_edit_title),
        iconVector = Icons.Filled.CreateNewFolder,
        color = BrewChat,
    ) {
        BrewDialogContent {
            LazyColumn(modifier = Modifier.heightIn(max = 440.dp)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        field(name, { name = it }, stringResource(R.string.chat_groups_name_label))
                        field(
                            prompt,
                            { prompt = it },
                            stringResource(R.string.chat_groups_prompt_label),
                            singleLine = false,
                            minLines = 2,
                            maxLines = 4,
                        )
                        Text(
                            text = stringResource(R.string.chat_groups_prompt_hint),
                            color = BrewMuted,
                            fontSize = 11.sp,
                        )
                        // ── 专属模型（可选，2026-12-13 改为选择式）──
                        // 放在「能力收窄」之前：心智顺序是"这个 agent 是谁（人设）→
                        // 用什么脑子（模型）→ 能碰什么（收窄）"。
                        sectionTitle(stringResource(R.string.chat_groups_model_section))
                        selectField(
                            label = stringResource(R.string.chat_groups_model_provider_label),
                            display = providers.firstOrNull { it.id == modelProviderId }
                                ?.let { com.rokidlab.phone.ai.llm.ProviderCatalog.byId(it.id)?.name ?: it.id }
                                ?: stringResource(R.string.chat_groups_model_follow_global),
                            expanded = providerMenuExpanded,
                            onToggle = {
                                providerMenuExpanded = true
                                modelMenuExpanded = false
                            },
                            onDismiss = { providerMenuExpanded = false },
                            options = listOf("" to stringResource(R.string.chat_groups_model_follow_global)) +
                                providers.map { p ->
                                    p.id to (com.rokidlab.phone.ai.llm.ProviderCatalog.byId(p.id)?.name ?: p.id)
                                },
                            onPick = { picked ->
                                // 换供应商即清模型：旧模型不属于新供应商，留着会派错
                                if (picked != modelProviderId) {
                                    modelProviderId = picked
                                    modelName = ""
                                }
                            },
                        )
                        if (modelProviderId.isNotBlank()) {
                            selectField(
                                label = stringResource(R.string.chat_groups_model_name_label),
                                display = modelName.ifBlank { stringResource(R.string.chat_groups_model_pick_hint) },
                                expanded = modelMenuExpanded,
                                onToggle = {
                                    modelMenuExpanded = true
                                    providerMenuExpanded = false
                                },
                                onDismiss = { modelMenuExpanded = false },
                                options = modelOptions.map { it to it },
                                onPick = { modelName = it },
                            )
                        }
                        Text(
                            text = stringResource(R.string.chat_groups_model_hint),
                            color = BrewMuted,
                            fontSize = 11.sp,
                        )
                        // ── 记忆（2026-12-17 分组作用域，对齐 Claude Projects 的 “Use account memory”）──
                        // 放在「用什么脑子（模型）→ 记得什么（记忆）→ 能碰什么（收窄）」中间：
                        // 这是分组级开关，决定本组对话是否额外看到账户级长期记忆；本组记忆恒共享。
                        sectionTitle(stringResource(R.string.chat_groups_memory_section))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.chat_groups_account_memory_label),
                                    color = BrewTextBright,
                                    fontSize = 13.sp,
                                )
                            }
                            Switch(
                                checked = useAccountMemory,
                                onCheckedChange = { useAccountMemory = it },
                            )
                        }
                        Text(
                            text = stringResource(R.string.chat_groups_account_memory_hint),
                            color = BrewMuted,
                            fontSize = 11.sp,
                        )
                        sectionTitle(stringResource(R.string.chat_groups_cap_section))
                        Text(
                            text = stringResource(R.string.chat_groups_cap_hint),
                            color = BrewMuted,
                            fontSize = 11.sp,
                        )
                        // ── 工具预设（一键收窄，2026-12-16）──
                        // 放在三张排除表之前：先选「这个分组大概是什么用」（一套完整的
                        // 松紧度），再往下手工微调；不放最后是因为最后的位置用户以为
                        // 是"提交前确认"，而它其实是要覆盖上面的勾选的。
                        sectionTitle(stringResource(R.string.chat_groups_preset_section))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            GroupToolPresets.Preset.entries.forEach { preset ->
                                val selected = activePreset == preset
                                PresetChip(
                                    label = stringResource(preset.nameRes),
                                    selected = selected,
                                    onClick = {
                                        // 整体替换（见 GroupToolPresets 类注释）；已选中再点 = 清空工具收窄
                                        disabledTools = if (selected) {
                                            emptySet()
                                        } else {
                                            presetExclusions[preset] ?: emptySet()
                                        }
                                    },
                                )
                            }
                        }
                        Text(
                            text = activePreset?.let { stringResource(it.descRes) }
                                ?: stringResource(R.string.chat_groups_preset_hint),
                            color = BrewMuted,
                            fontSize = 11.sp,
                        )
                    }
                }
                // ── MCP server 收窄 ──
                item {
                    sectionTitle(
                        stringResource(R.string.chat_groups_cap_mcp, disabledMcpServers.size)
                    )
                }
                if (mcpServers.isEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.chat_groups_cap_mcp_empty),
                            color = BrewMuted,
                            fontSize = 11.sp,
                        )
                    }
                } else {
                    items(mcpServers, key = { it.config.id }) { st ->
                        NarrowOption(
                            title = st.config.name,
                            subtitle = if (st.connected) {
                                stringResource(R.string.mcp_status_connected, st.tools.size)
                            } else {
                                stringResource(R.string.mcp_status_disconnected)
                            },
                            checked = st.config.id in disabledMcpServers,
                            onToggle = { on ->
                                disabledMcpServers = if (on) {
                                    disabledMcpServers + st.config.id
                                } else {
                                    disabledMcpServers - st.config.id
                                }
                            },
                        )
                    }
                }
                // ── 技能收窄 ──
                item {
                    sectionTitle(
                        stringResource(R.string.chat_groups_cap_skills, disabledSkills.size)
                    )
                }
                if (skills.isEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.chat_groups_cap_skills_empty),
                            color = BrewMuted,
                            fontSize = 11.sp,
                        )
                    }
                } else {
                    items(skills, key = { it.name }) { s ->
                        NarrowOption(
                            title = s.name,
                            subtitle = s.description.take(60),
                            checked = s.name in disabledSkills,
                            onToggle = { on ->
                                disabledSkills = if (on) {
                                    disabledSkills + s.name
                                } else {
                                    disabledSkills - s.name
                                }
                            },
                        )
                    }
                }
                // ── 工具收窄（带搜索） ──
                item {
                    sectionTitle(
                        stringResource(R.string.chat_groups_cap_tools, disabledTools.size)
                    )
                    field(
                        toolQuery,
                        { toolQuery = it },
                        stringResource(R.string.chat_groups_cap_tools_search),
                    )
                }
                items(filteredTools, key = { it.name }) { meta ->
                    NarrowOption(
                        title = meta.displayName(ctx),
                        subtitle = meta.name,
                        checked = meta.name in disabledTools,
                        onToggle = { on ->
                            disabledTools = if (on) {
                                disabledTools + meta.name
                            } else {
                                disabledTools - meta.name
                            }
                        },
                    )
                }
            }
        }
        BrewDialogActions {
            BrewDialogButton(
                text = stringResource(R.string.chat_common_cancel),
                onClick = onDismiss,
                color = BrewMuted,
            )
            Spacer(Modifier.width(8.dp))
            BrewDialogButton(
                text = stringResource(R.string.chat_common_confirm),
                onClick = {
                    onConfirm(
                        GroupEditResult(
                            name = name,
                            prompt = prompt,
                            disabledTools = disabledTools,
                            disabledMcpServers = disabledMcpServers,
                            disabledSkills = disabledSkills,
                            modelProviderId = modelProviderId,
                            modelName = modelName,
                            useAccountMemory = useAccountMemory,
                        )
                    )
                },
                enabled = name.isNotBlank(),
                color = BrewChat,
            )
        }
    }
}

/**
 * 工具预设的单个 chip（胶囊形，选中 = 当前排除表正好等于这个预设）。
 *
 * 风格对齐 `SessionTraceDialog` 的 `FilterChip`（圆角 999dp、11sp、BrewChat 高亮），
 * 区别是未选中态给了描边 + 面板底 —— 在对话框里一排灰字容易看成纯文本标签，
 * 用户不知道该点。
 */
@Composable
private fun PresetChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) BrewBg else BrewMuted,
        fontSize = 11.sp,
        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) BrewChat else BrewPanel)
            .border(1.dp, if (selected) BrewChat else BrewBorder, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

/**
 * 能力收窄的单个勾选行（复选框 + 主副标题，整行可点）。
 * 选中态 = 「该分组停用此项」——见 [GroupEditorDialog] 的排除语义。
 */
@Composable
private fun NarrowOption(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { onToggle(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onToggle(it) },
            modifier = Modifier.size(32.dp),
        )
        Spacer(Modifier.width(4.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = BrewTextBright,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = BrewMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (checked) {
            Text(
                text = stringResource(R.string.chat_groups_cap_narrowed),
                color = BrewRed,
                fontSize = 10.sp,
            )
        }
    }
}

/**
 * 「移动到分组」选择对话框：未分组 + 全部分组，单选。
 * 确认才生效（与删除会话的确认同口径 —— 误触不该直接改归属）。
 */
@Composable
private fun MoveSessionDialog(
    currentGroupId: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val groups = ChatGroupStore.sorted(ChatStateHolder.groups.toList())
    var selected by remember { mutableStateOf(currentGroupId) }
    BrewDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.chat_groups_move_title),
        iconVector = Icons.AutoMirrored.Filled.DriveFileMove,
        color = BrewInfo,
    ) {
        BrewDialogContent {
            MoveOption(
                label = stringResource(R.string.chat_groups_ungrouped),
                selected = selected.isEmpty(),
                onClick = { selected = "" },
            )
            groups.forEach { g ->
                MoveOption(
                    label = g.name,
                    selected = selected == g.id,
                    onClick = { selected = g.id },
                )
            }
        }
        BrewDialogActions {
            BrewDialogButton(
                text = stringResource(R.string.chat_common_cancel),
                onClick = onDismiss,
                color = BrewMuted,
            )
            Spacer(Modifier.width(8.dp))
            BrewDialogButton(
                text = stringResource(R.string.chat_common_confirm),
                onClick = { onConfirm(selected) },
                color = BrewInfo,
            )
        }
    }
}

/** 移动对话框的单个选项（RadioButton + 名称，整行可点） */
@Composable
private fun MoveOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = BrewTextBright,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 重命名对话框 */
@Composable
private fun RenameSessionDialog(
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    BrewDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.chat_sessions_rename_title),
        iconVector = Icons.Filled.Edit,
        color = BrewInfo,
    ) {
        BrewDialogContent {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth(),
                label = {
                    Text(
                        stringResource(R.string.chat_sessions_rename_hint),
                        color = BrewMuted,
                        fontSize = 13.sp,
                    )
                },
                singleLine = true,
                textStyle = TextStyle(color = BrewTextBright, fontSize = 14.sp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onConfirm(text) }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BrewChat,
                    unfocusedBorderColor = BrewBorder,
                    focusedTextColor = BrewTextBright,
                    unfocusedTextColor = BrewTextBright,
                    cursorColor = BrewChat,
                ),
            )
        }
        BrewDialogActions {
            BrewDialogButton(
                text = stringResource(R.string.chat_common_cancel),
                onClick = onDismiss,
                color = BrewMuted,
            )
            Spacer(Modifier.width(8.dp))
            BrewDialogButton(
                text = stringResource(R.string.chat_common_confirm),
                onClick = { onConfirm(text) },
                color = BrewInfo,
            )
        }
    }
}

/**
 * 会话时间：今天只显示时分，今年显示月日，跨年才带年份 —— 列表信息密度有限，
 * 完整时间戳对"找上次那个对话"没有帮助。
 */
private fun formatSessionTime(ctx: android.content.Context, ms: Long): String {
    if (ms <= 0L) return ""
    val target = Calendar.getInstance().apply { timeInMillis = ms }
    val now = Calendar.getInstance()
    val sameDay = target.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
        target.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    val pattern = when {
        sameDay -> "HH:mm"
        target.get(Calendar.YEAR) == now.get(Calendar.YEAR) ->
            ctx.getString(R.string.date_month_day_pattern)
        else -> ctx.getString(R.string.date_year_month_day_pattern)
    }
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms))
}
