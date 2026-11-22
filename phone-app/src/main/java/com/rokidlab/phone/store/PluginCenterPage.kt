package com.rokidlab.phone.store

import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.SkillRegistry
import com.rokidlab.phone.ai.dsh.DshIndexSourceStore
import com.rokidlab.phone.ai.dsh.DshPetSkinImporter
import com.rokidlab.phone.ai.dsh.DshSidePanelImporter
import com.rokidlab.phone.ai.dsh.SidePanelSectionStore
import com.rokidlab.phone.ai.dsh.DshPluginIndex
import com.rokidlab.phone.ai.dsh.PluginClassifier
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.ai.mcp.McpServerConfig
import com.rokidlab.phone.ai.mcp.McpServerStore
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.BrewAmber
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewTextBright
import com.rokidlab.phone.util.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * dsh 插件中心（POC）：同款外壳（Discover / 索引源管理 / 安装确认）+ 原生内核（复用 Lab 受管通道）。
 *
 * 🚨 定位（见 docs/dsh-plugin-compat-design.md）：
 * - 索引是第三方内容，官方只查格式不查声明真假 ⇒ 来源坐标必须展示给用户确认，不自动下载第三方代码；
 * - 分类只有「线索」级置信度（索引无类型字段）⇒ 低于 HIGH 要用户确认；
 * - 安装落到既有通道：MCP → McpServerStore（预填一条**默认停用、不信任**的配置，命令由用户补全）；
 *   SKILL → 跳到技能页用真实下载链接导入（dsh 索引给的是 npm/git 坐标，不是可直接下载的 md/zip URL）；
 *   PET_SKIN → 提取包内形象素材为 Lab 桌宠皮肤（不执行包内代码，见 DshPetSkinImporter）；
 *   GUARD/DESKTOP/UNKNOWN → 只展示，不给安装按钮。
 *
 * 本页不执行任何 JS、不写 agent 主循环、不改 ApprovalGuard —— 全部是纯增量。
 */
@Composable
internal fun PluginCenterPage(
    app: LabApplication,
    onBack: () -> Unit,
    onNavigateMcp: () -> Unit,
    onNavigateSkills: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var sources by remember { mutableStateOf(DshIndexSourceStore.load(ctx)) }
    var results by remember {
        mutableStateOf<Map<String, DshPluginIndex.Result>>(emptyMap())
    }
    var tab by remember { mutableStateOf(0) } // 0 = Discover, 1 = Installed
    var busy by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // 默认只留能落到 Lab 受管通道（MCP/SKILL）的插件；装不了的只占列表不产生价值。
    var showUninstallable by remember { mutableStateOf(false) }
    var addingSource by remember { mutableStateOf(false) }
    // 桌宠造型提取进行中（同一时刻只允许一个，防止重复下载/覆盖）
    var importingSkin by remember { mutableStateOf(false) }
    var importingSection by remember { mutableStateOf(false) }
    var confirm by remember {
        mutableStateOf<Pair<DshPluginIndex.Plugin, PluginClassifier.Route>?>(null)
    }

    // 只在「源 URL 集合」变化时重载，避免 lastError 落盘回写 sources 后自触发无限循环。
    val sourceUrls = sources.map { it.url }.toSet()
    LaunchedEffect(sourceUrls) {
        if (sources.isEmpty()) {
            results = emptyMap()
            return@LaunchedEffect
        }
        busy = true
        val next = HashMap<String, DshPluginIndex.Result>()
        withContext(Dispatchers.IO) {
            sources.forEach { src ->
                val text = runCatching {
                    HttpClient.getString(
                        src.url,
                        headers = mapOf("User-Agent" to "RokidLab/1.0 (PluginCenter)"),
                    )
                }.getOrNull()
                next[src.url] = if (text == null) {
                    DshPluginIndex.Result.Invalid("$", "无法获取索引（网络失败或地址不可达）")
                } else {
                    DshPluginIndex.parse(text)
                }
            }
        }
        val updated = sources.map { src ->
            val err = (next[src.url] as? DshPluginIndex.Result.Invalid)?.let {
                "${it.jsonPath}: ${it.reason}"
            }
            src.copy(lastError = err, lastLoadedAt = System.currentTimeMillis())
        }
        DshIndexSourceStore.save(ctx, updated)
        sources = updated
        results = next
        busy = false
    }

    // 🚨 内存护栏：索引动辄 1.5 万条。过滤结果只随「结果/查询/源集合/开关」变化重算一次；
    // 列表本体交给下面的 LazyColumn 懒加载——绝不 forEach 全量组合，否则十几万个
    // Compose 节点会瞬间吃光 256MB 堆（真机 OOM 实证）。
    val filteredBySource = remember(results, query, sourceUrls, showUninstallable) {
        val q = query.trim().lowercase()
        sources.associate { src ->
            val ok = results[src.url] as? DshPluginIndex.Result.Ok
            val all = ok?.index?.plugins ?: emptyList()
            val matched = all.filter { p ->
                q.isBlank() || listOfNotNull(
                    p.name, p.author, p.title?.display("zh"), p.description?.display("zh"),
                ).any { it.contains(q, ignoreCase = true) }
            }
            // 默认只展示能进 MCP/SKILL 通道的插件；其余类型没有安装出口，留着只是噪音。
            // 「显示全部」开关打开时才保留全部——判据与卡片是否给安装按钮共用同一个函数。
            val list = if (showUninstallable) matched else matched.filter(::isInstallable)
            src.url to list
        }
    }

    // 每个源被隐藏的条数，用于列表头提示「已隐藏 N 个无法安装的插件」。
    val hiddenCountBySource = remember(results, showUninstallable) {
        if (showUninstallable) {
            emptyMap()
        } else {
            sources.associate { src ->
                val ok = results[src.url] as? DshPluginIndex.Result.Ok
                src.url to (ok?.index?.plugins?.count { !isInstallable(it) } ?: 0)
            }
        }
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
                    text = stringResource(R.string.plugin_center_title),
                    color = BrewTextBright,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onBack) {
                    Text(stringResource(R.string.done), color = BrewChat, fontWeight = FontWeight.Bold)
                }
            }
            Text(
                text = stringResource(R.string.plugin_center_hint),
                color = BrewMuted,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))

            // Discover / Installed 切换
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { tab = 0 }) {
                    Text(
                        stringResource(R.string.plugin_center_discover),
                        color = if (tab == 0) BrewChat else BrewMuted,
                        fontWeight = if (tab == 0) FontWeight.Bold else FontWeight.Normal,
                    )
                }
                TextButton(onClick = { tab = 1 }) {
                    Text(
                        stringResource(R.string.plugin_center_installed),
                        color = if (tab == 1) BrewChat else BrewMuted,
                        fontWeight = if (tab == 1) FontWeight.Bold else FontWeight.Normal,
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { showUninstallable = !showUninstallable }) {
                    Text(
                        stringResource(
                            if (showUninstallable) R.string.plugin_center_only_installable
                            else R.string.plugin_center_show_all,
                        ),
                        color = BrewChat,
                        fontSize = 12.sp,
                    )
                }
                TextButton(onClick = { addingSource = true }) {
                    Text("+ " + stringResource(R.string.plugin_center_add_source), color = BrewChat)
                }
            }

            // 🚨 必须 LazyColumn：默认源 1.5 万条，Column + forEach 会全量组合导致 OOM。
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (tab == 0) {
                    if (sources.isEmpty()) {
                        item(key = "no-source") {
                            Text(
                                stringResource(R.string.plugin_center_no_source),
                                color = BrewMuted,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(vertical = 16.dp),
                            )
                        }
                    }
                    sources.forEach { src ->
                        item(key = "src:${src.url}") {
                            SourceBlock(
                                url = src.url,
                                lastError = src.lastError,
                                loading = busy,
                                hasResult = results[src.url] is DshPluginIndex.Result.Ok,
                                hiddenCount = hiddenCountBySource[src.url] ?: 0,
                                query = query,
                                onQueryChange = { query = it },
                                onRemove = { sources = DshIndexSourceStore.remove(ctx, src.url) },
                            )
                        }
                        filteredBySource[src.url]?.let { list ->
                            if (list.isEmpty() && query.isBlank() && busy.not()) {
                                item(key = "empty:${src.url}") {
                                    Text(
                                        stringResource(R.string.plugin_center_no_installable),
                                        color = BrewMuted,
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                                    )
                                }
                            }
                            items(list, key = { "${src.url}|${it.name}|${it.versions.firstOrNull()?.version.orEmpty()}" }) { p ->
                                Box(Modifier.padding(horizontal = 12.dp)) {
                                    PluginCard(p, onInstall = { plugin, route -> confirm = plugin to route })
                                }
                            }
                        }
                    }
                } else {
                    item(key = "installed") {
                        val servers = remember { McpServerStore.load(ctx) }
                        val skills = remember { SkillRegistry.listSkills(ctx) }
                        Text(
                            stringResource(R.string.plugin_center_installed_mcp, servers.size),
                            color = BrewTextBright,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        servers.forEach {
                            Text("· ${it.name}", color = BrewMuted, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            stringResource(R.string.plugin_center_installed_skill, skills.size),
                            color = BrewTextBright,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        skills.forEach {
                            Text("· ${it.name}", color = BrewMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }

    if (addingSource) {
        AddSourceDialog(
            onDismiss = { addingSource = false },
            onAdd = { url ->
                val err = DshIndexSourceStore.validateSourceUrl(url)
                if (err != null) {
                    Toast.makeText(ctx, err, Toast.LENGTH_LONG).show()
                } else {
                    sources = DshIndexSourceStore.upsert(
                        ctx,
                        DshIndexSourceStore.DshIndexSource(
                            url = url.trim(),
                            addedAt = System.currentTimeMillis(),
                        ),
                    )
                    query = ""
                    addingSource = false
                }
            },
        )
    }

    val pending = confirm
    if (pending != null) {
        val (plugin, route) = pending
        InstallConfirmDialog(
            name = plugin.title?.display("zh") ?: plugin.name,
            target = when (route.target) {
                PluginClassifier.Target.MCP -> stringResource(R.string.plugin_target_mcp)
                PluginClassifier.Target.SKILL -> stringResource(R.string.plugin_target_skill)
                PluginClassifier.Target.PET_SKIN -> stringResource(R.string.plugin_target_pet_skin)
                PluginClassifier.Target.SIDEBAR -> stringResource(R.string.plugin_target_sidebar)
                else -> route.target.name
            },
            sourceHint = route.sourceHint.orEmpty(),
            onDismiss = { confirm = null },
            onConfirm = {
                confirm = null
                Log.d("PluginCenter", "confirm install: ${plugin.name} target=${route.target} src=${route.sourceHint}")
                when (route.target) {
                    PluginClassifier.Target.MCP -> {
                        // 预填一条配置：命令留空、默认停用、不信任 —— 用户到 MCP 页补全并显式决定。
                        val id = "mcp-dsh-" + plugin.name.hashCode().toUInt().toString(16).take(10)
                        if (McpServerStore.load(ctx).none { it.id == id }) {
                            McpServerStore.upsert(
                                ctx,
                                McpServerConfig(
                                    id = id,
                                    name = plugin.title?.display("zh") ?: plugin.name,
                                    url = "",
                                    stdioCommand = "",
                                    enabled = false,
                                    trusted = false,
                                    addedAt = System.currentTimeMillis(),
                                ),
                            )
                            Toast.makeText(
                                ctx,
                                R.string.plugin_center_mcp_added,
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            Toast.makeText(
                                ctx,
                                R.string.plugin_center_already_added,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        onNavigateMcp()
                    }
                    PluginClassifier.Target.SKILL -> {
                        // dsh 索引给的是 npm/git 坐标，不是可直接下载的 .md/.zip URL；
                        // 不猜测、不自动下载第三方代码 —— 跳到技能页用真实链接导入。
                        Toast.makeText(
                            ctx,
                            R.string.plugin_center_skill_hint,
                            Toast.LENGTH_LONG,
                        ).show()
                        onNavigateSkills()
                    }
                    PluginClassifier.Target.PET_SKIN -> {
                        // 桌宠造型：下载 npm 包 → TarReader 提素材 → 真图校验 → pet.skin 落盘 + 换装。
                        // ⚠️ 全程不执行包内任何代码（提取器边界见 DshPetSkinImporter）。
                        if (!importingSkin) {
                            importingSkin = true
                            Toast.makeText(ctx, R.string.plugin_center_pet_start, Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val rec = DshPluginIndex.recommended(plugin)
                                val result = DshPetSkinImporter.importFromNpm(
                                    ctx,
                                    plugin.name,
                                    rec?.version.orEmpty(),
                                    rec?.source,
                                    plugin.title?.display("zh").orEmpty(),
                                )
                                importingSkin = false
                                when (result) {
                                    is PetSkinStore.ImportResult.Ok -> {
                                        // 换装已生效（importer 内 setActive）；提示装了哪个
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_pet_ok, result.skin.name),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                    is PetSkinStore.ImportResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_pet_fail, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        }
                    }
                    PluginClassifier.Target.SIDEBAR -> {
                        // 侧栏面板：下载 npm 包 → TarReader 提 manifest/README/插槽指纹 →
                        // sidepanel.section 落盘为快捷面板信息卡。
                        // ⚠️ client.js 只做文本扫描，绝不执行包内任何代码（见 DshSidePanelImporter）。
                        if (!importingSection) {
                            importingSection = true
                            Toast.makeText(ctx, R.string.plugin_center_sidebar_start, Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val rec = DshPluginIndex.recommended(plugin)
                                val result = DshSidePanelImporter.importFromNpm(
                                    ctx,
                                    plugin.name,
                                    rec?.version.orEmpty(),
                                    rec?.source,
                                    plugin.title?.display("zh").orEmpty(),
                                    slotLineLabel = { slots ->
                                        ctx.getString(R.string.dsh_side_slots_line, slots)
                                    },
                                    noteLine = ctx.getString(R.string.dsh_side_note),
                                    runnableNote = ctx.getString(R.string.dsh_side_note_runnable),
                                )
                                importingSection = false
                                when (result) {
                                    is SidePanelSectionStore.ImportResult.Ok -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_sidebar_ok, result.section.title),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                    is SidePanelSectionStore.ImportResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_sidebar_fail, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        }
                    }
                    else -> Unit // 其余目标不给安装按钮，这里是兜底
                }
            },
        )
    }
}

/**
 * 失败原因本地化：导入器的 reason 是内部英文技术串，直接弹给用户不可读——
 * 按已知模式映射成语言包文案，未知模式才落到带原始串的兜底。
 */
private fun localizeFailReason(ctx: android.content.Context, reason: String): String = when {
    reason.contains("no usable image") -> ctx.getString(R.string.plugin_center_fail_no_image)
    reason.contains("no client.js") -> ctx.getString(R.string.plugin_center_side_fail_no_client)
    reason.contains("registers no sidebar slot") -> ctx.getString(R.string.plugin_center_side_fail_no_slot)
    reason.contains("no package.json") -> ctx.getString(R.string.plugin_center_side_fail_no_manifest)
    reason.contains("404") -> ctx.getString(R.string.plugin_center_fail_not_found)
    reason.contains("too large") -> ctx.getString(R.string.plugin_center_fail_too_large)
    else -> ctx.getString(R.string.plugin_center_fail_generic, reason)
}

/** 单个索引源的头部：URL / 加载错误 / 搜索框。插件列表由外层 LazyColumn 懒加载，不在这里全量组合。 */
@Composable
private fun SourceBlock(
    url: String,
    lastError: String?,
    loading: Boolean,
    hasResult: Boolean,
    hiddenCount: Int,
    query: String,
    onQueryChange: (String) -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BrewPanel)
            .border(1.dp, BrewBorder, RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = url,
                color = BrewTextBright,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRemove) {
                Text(stringResource(R.string.plugin_center_remove), color = BrewAmber, fontSize = 12.sp)
            }
        }
        if (loading) {
            Text(stringResource(R.string.plugin_center_loading), color = BrewAmber, fontSize = 11.sp)
        }
        val err = lastError
        if (err != null) {
            Text(
                stringResource(R.string.plugin_center_index_error, err),
                color = BrewAmber,
                fontSize = 11.sp,
            )
        }
        if (hasResult) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.plugin_center_search), color = BrewMuted, fontSize = 12.sp) },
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
        if (hasResult && hiddenCount > 0) {
            Text(
                stringResource(R.string.plugin_center_hidden_count, hiddenCount),
                color = BrewMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** 插件卡片：标题/作者/推荐版本/路由建议/来源坐标 + 安装按钮。 */
@Composable
private fun PluginCard(
    plugin: DshPluginIndex.Plugin,
    onInstall: (DshPluginIndex.Plugin, PluginClassifier.Route) -> Unit,
) {
    val route = remember(plugin) { PluginClassifier.fromIndex(plugin) }
    val rec = remember(plugin) { DshPluginIndex.recommended(plugin) }
    val installable = isInstallable(plugin)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(BrewPanelHi.copy(alpha = 0.5f))
            .border(1.dp, BrewBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (installable) BrewChat else BrewMuted),
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = plugin.title?.display("zh") ?: plugin.name,
                color = BrewTextBright,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            rec?.let {
                Text(
                    it.version,
                    color = BrewMuted,
                    fontSize = 11.sp,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
            }
        }
        plugin.description?.display("zh")?.let { desc ->
            Text(
                desc,
                color = BrewTextBright,
                fontSize = 12.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        val meta = buildList {
            plugin.category?.let { add(it) }
            plugin.sortValues["stars"]?.let { add("★ ${formatCount(it)}") }
            plugin.sortValues["downloads"]?.let { add("↓ ${formatCount(it)}") }
            if (plugin.labels.any { it.equals("install-verified", ignoreCase = true) }) {
                add(stringResource(R.string.plugin_center_verified))
            }
        }
        if (meta.isNotEmpty()) {
            Text(
                meta.joinToString("  ·  "),
                color = BrewMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        plugin.author?.let {
            Text(stringResource(R.string.plugin_center_author, it), color = BrewMuted, fontSize = 11.sp)
        }
        Text(
            stringResource(
                R.string.plugin_center_route,
                when (route.target) {
                    PluginClassifier.Target.MCP -> stringResource(R.string.plugin_target_mcp)
                    PluginClassifier.Target.SKILL -> stringResource(R.string.plugin_target_skill)
                    PluginClassifier.Target.PET_SKIN -> stringResource(R.string.plugin_target_pet_skin)
                    PluginClassifier.Target.SIDEBAR -> stringResource(R.string.plugin_target_sidebar)
                    PluginClassifier.Target.GUARD_MAPPING -> stringResource(R.string.plugin_target_guard)
                    PluginClassifier.Target.DESKTOP_ONLY -> stringResource(R.string.plugin_target_desktop)
                    PluginClassifier.Target.UNKNOWN -> stringResource(R.string.plugin_target_unknown)
                },
                when (route.confidence) {
                    PluginClassifier.Confidence.HIGH -> stringResource(R.string.plugin_conf_high)
                    PluginClassifier.Confidence.MEDIUM -> stringResource(R.string.plugin_conf_medium)
                    PluginClassifier.Confidence.LOW -> stringResource(R.string.plugin_conf_low)
                },
            ),
            color = if (installable) BrewChat else BrewMuted,
            fontSize = 11.sp,
        )
        Text(route.reason, color = BrewMuted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        route.sourceHint?.let {
            Text(
                stringResource(R.string.plugin_center_source, it),
                color = BrewMuted,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (installable) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { onInstall(plugin, route) }) {
                    Text(stringResource(R.string.plugin_center_install), color = BrewChat, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun AddSourceDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var url by remember { mutableStateOf("") }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BrewPanel)
                .border(1.dp, BrewBorder, RoundedCornerShape(16.dp))
                .padding(18.dp),
        ) {
            Text(
                stringResource(R.string.plugin_center_add_source_title),
                color = BrewTextBright,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.plugin_center_add_source_hint),
                color = BrewMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                textStyle = TextStyle(color = BrewTextBright, fontSize = 13.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BrewChat,
                    unfocusedBorderColor = BrewBorder,
                    focusedTextColor = BrewTextBright,
                    unfocusedTextColor = BrewTextBright,
                    cursorColor = BrewChat,
                ),
            )
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.mcp_cancel), color = BrewMuted)
                }
                TextButton(onClick = { onAdd(url) }) {
                    Text(stringResource(R.string.mcp_save), color = BrewChat, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** 安装确认：来源坐标来自第三方声明，必须展示并让用户确认后才进通道。 */
@Composable
private fun InstallConfirmDialog(
    name: String,
    target: String,
    sourceHint: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BrewPanel)
                .border(1.dp, BrewBorder, RoundedCornerShape(16.dp))
                .padding(18.dp),
        ) {
            Text(
                stringResource(R.string.plugin_center_confirm_title, name),
                color = BrewTextBright,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.plugin_center_confirm_body, target),
                color = BrewMuted,
                fontSize = 13.sp,
            )
            if (sourceHint.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.plugin_center_source, sourceHint),
                    color = BrewChat,
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.plugin_center_confirm_warn),
                color = BrewAmber,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.mcp_cancel), color = BrewMuted)
                }
                TextButton(onClick = onConfirm) {
                    Text(stringResource(R.string.plugin_center_install), color = BrewChat, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/**
 * 插件是否「有安装出口」——能落到 MCP / Skill 受管通道，或桌宠造型可提取（pet.skin 插座），
 * 或侧栏面板可提取信息卡（sidepanel.section 插座）。
 * 🚨 单一判据：过滤列表和卡片按钮共用它，避免「列表里出现了却没有安装按钮」的割裂。
 */
private fun isInstallable(p: DshPluginIndex.Plugin): Boolean {
    val t = PluginClassifier.fromIndex(p).target
    return t == PluginClassifier.Target.MCP || t == PluginClassifier.Target.SKILL ||
        t == PluginClassifier.Target.PET_SKIN || t == PluginClassifier.Target.SIDEBAR
}

/** 热度数字缩写：80566 → 80.5k，1169441 → 1.2m；保持短，避免卡片被撑宽。 */
private fun formatCount(v: Double): String {
    if (!v.isFinite() || v <= 0.0) return "0"
    return when {
        v >= 1_000_000.0 -> "${(v / 1_000_000.0).toInt()}m"
        v >= 1_000.0 -> {
            val k = v / 1_000.0
            if (k >= 100.0) "${k.toInt()}k" else String.format(java.util.Locale.US, "%.1f", k) + "k"
        }
        else -> v.toInt().toString()
    }
}
