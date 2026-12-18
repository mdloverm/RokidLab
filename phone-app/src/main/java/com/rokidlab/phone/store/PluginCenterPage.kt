package com.rokidlab.phone.store

import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.SkillRegistry
import com.rokidlab.phone.ai.dsh.DshCapabilities
import com.rokidlab.phone.ai.dsh.DshCategorySupport
import com.rokidlab.phone.ai.dsh.DshChannelSupport
import com.rokidlab.phone.ai.dsh.DshDownloadEvent
import com.rokidlab.phone.ai.dsh.DshDownloadPhase
import com.rokidlab.phone.ai.dsh.DshHostPluginStore
import com.rokidlab.phone.ai.dsh.DshHostTarballInstaller
import com.rokidlab.phone.ai.dsh.DshImportErrorCode
import com.rokidlab.phone.ai.dsh.DshImportErrors
import com.rokidlab.phone.ai.dsh.DshIndexCache
import com.rokidlab.phone.ai.dsh.DshIndexSourceStore
import com.rokidlab.phone.ai.dsh.DshPetSkinImporter
import com.rokidlab.phone.ai.dsh.DshPluginCenterSupport
import com.rokidlab.phone.ai.dsh.DshPluginMetaCache
import com.rokidlab.phone.ai.dsh.DshSidePanelImporter
import com.rokidlab.phone.ai.dsh.DshThemeImporter
import com.rokidlab.phone.ai.dsh.DshVersionCompat
import com.rokidlab.phone.ai.dsh.DshWallpaperImporter
import com.rokidlab.phone.ai.dsh.McpTarballInstaller
import com.rokidlab.phone.ai.dsh.DshSkillTarballInstaller
import com.rokidlab.phone.ai.dsh.SidePanelSectionStore
import com.rokidlab.phone.ai.dsh.DshPluginIndex
import com.rokidlab.phone.ai.dsh.PluginClassifier
import com.rokidlab.phone.ai.dsh.PetSkinStore
import com.rokidlab.phone.ai.dsh.WallpaperImportResult
import com.rokidlab.phone.ai.dsh.WallpaperStore
import com.rokidlab.phone.ai.dsh.ThemeImportResult
import com.rokidlab.phone.ai.dsh.ThemeStore
import com.rokidlab.phone.ai.mcp.McpServerStore
import com.rokidlab.phone.app.LabApplication
import com.rokidlab.phone.design.BrewAmber
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewCoral
import com.rokidlab.phone.design.BrewCyan
import com.rokidlab.phone.design.BrewInfo
import com.rokidlab.phone.design.BrewMagenta
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewText
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewPurple
import com.rokidlab.phone.design.BrewSuccess
import com.rokidlab.phone.design.BrewTextBright
import com.rokidlab.phone.design.BrewWarning
import com.rokidlab.phone.util.HttpClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * dsh 插件中心（POC）：同款外壳（Discover / 索引源管理 / 安装确认）+ 原生内核（复用 Lab 受管通道）。
 *
 * 🚨 定位（见 docs/dsh-plugin-compat-design.md）：
 * - 索引是第三方内容，官方只查格式不查声明真假 ⇒ 来源坐标必须展示给用户确认，不自动下载第三方代码；
 * - 分类只有「线索」级置信度（索引无类型字段）⇒ 低于 HIGH 要用户确认；
 * - 安装落到既有通道：MCP → McpTarballInstaller 一键装（下载解包 + 预填 `node <入口>`，
 *   **默认停用、不信任**，用户到 MCP 页显式启用）；
 *   SKILL → DshSkillTarballInstaller 直装（下载 npm/git 包 → 过滤技能文件重打包 →
 *   installFromZip 既有校验管线；包内无 SKILL.md 如实失败）；
 *   PET_SKIN → 提取包内形象素材为 Lab 桌宠皮肤（不执行包内代码，见 DshPetSkinImporter）；
 *   GUARD/DESKTOP/UNKNOWN → 只展示，不给安装按钮。
 *
 * 本页不执行任何 JS、不写 agent 主循环、不改 ApprovalGuard —— 全部是纯增量。
 */
@Composable
internal fun PluginCenterPage(
    app: LabApplication,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var sources by remember { mutableStateOf(DshIndexSourceStore.load(ctx)) }
    // 进程级解析缓存预热（2026-11-23 用户反馈「每次进中心都要加载一次」）：Dialog 每次开关
    // 都整页卸载、重解析 10MB 索引太浪费——进页先把上次解析结果直接摆出来（零等待），
    // 后台走既有 etag/6h 协商静默刷新。
    var results by remember {
        mutableStateOf<Map<String, DshPluginIndex.Result>>(
            sources.mapNotNull { s -> DshIndexMemCache.get(s.url)?.let { s.url to it } }.toMap(),
        )
    }
    // 页面路由（2026-11-23 设计稿三改）：0=HOME 发现/精选/列表；1=INSTALLED 已装
    // （主页面风格，从设置页进）；2=SOURCES 设置（管理索引源 + 查看已装入口）。
    // 版头只留右上 🔍 / ⚙ 两个图标（设计稿：搜索点击弹出搜索框；设置进管理页），
    // 「发现/已装」分段与常驻搜索框、添加源按钮全部撤下。
    var tab by remember { mutableStateOf(0) }
    var searchOpen by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var addingSource by remember { mutableStateOf(false) }
    // 桌宠造型提取进行中（同一时刻只允许一个，防止重复下载/覆盖）
    var importingSkin by remember { mutableStateOf(false) }
    // 壁纸提取进行中（同一时刻只允许一个）
    var importingWallpaper by remember { mutableStateOf(false) }
    var importingTheme by remember { mutableStateOf(false) }
    var importingSection by remember { mutableStateOf(false) }
    // MCP tarball 一键装进行中（同一时刻只允许一个）
    var importingMcp by remember { mutableStateOf(false) }
    // 技能 tarball 直装进行中（同一时刻只允许一个）
    var importingSkill by remember { mutableStateOf(false) }
    // 宿主半插件 tarball 安装 + 翻译器拉起进行中（2026-12-17 第 2 步 B）
    var importingHost by remember { mutableStateOf(false) }
    // ⑧ 安装过程可视反馈（2026-11-24 用户反馈「下载进度、出错原因都没显示」，对齐
    //    DSH 官方安装详情）：installStatus = 常驻状态行（当前源/已下载字节/失败换源），
    //    null = 空闲隐藏；忙时点击 toast 提示（此前静默吞点击——「很多时候没反应」主因之一）
    var installStatus by remember { mutableStateOf<String?>(null) }
    var confirm by remember {
        mutableStateOf<Pair<DshPluginIndex.Plugin, PluginClassifier.Route>?>(null)
    }
    // DSH 版本兼容闸门（2026-12-14）：compatInfo 以前只展示不拦截，不兼容插件照样可装。
    // 判定必须落在安装入口（三个 onInstall 共用），否则详情页徽章再显眼也只是提示。
    fun requestInstall(plugin: DshPluginIndex.Plugin, route: PluginClassifier.Route) {
        val info = DshPluginCenterSupport.compatInfo(plugin)
        if (info != null && info.state != DshPluginCenterSupport.CompatState.COMPATIBLE) {
            val label = ctx.getString(compatLabelRes(info.state))
            val reason = info.detail?.takeIf { it.isNotBlank() }
                ?: ctx.getString(
                    R.string.plugin_center_compat_baseline,
                    info.version,
                    ctx.getString(compatEvidenceRes(info.evidence)),
                )
            Toast.makeText(
                ctx,
                ctx.getString(R.string.plugin_center_install_blocked_compat, label, reason),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        confirm = plugin to route
    }
    // ① 分类 chips：当前选中的**安装通道**（null = 全部通道）。
    //    2026-12-18 分类改版：维度从「dsh 官方 16 类」换成「Lab 七通道」
    //    （壁纸/主题/桌宠/侧栏/技能/MCP/宿主）——官方 16 类回答的是「属于哪类业务」，
    //    对「能装到 Lab 哪儿」零信息量；七通道才是用户真正要的维度。
    //    通道归属有**真实数据**支撑（插件自己 package.json 里的作者声明字段，
    //    见 DshChannelSupport 的实测对比：清单判定可装率 42.8% vs 索引线索 8.3%）。
    //    官方 16 类不丢——降级为卡片 meta 行的副标签。
    var selectedChannel by remember { mutableStateOf<PluginClassifier.Target?>(null) }
    // ② 插件详情二级页：当前打开的插件
    var detail by remember { mutableStateOf<DshPluginIndex.Plugin?>(null) }
    // ③ 精选榜单（dsh.so top-rank，固定 URL）：null = 还没拉到/拉取失败
    var topRank by remember {
        mutableStateOf<DshPluginIndex.Result?>(DshIndexMemCache.get(DshPluginCenterSupport.TOP_RANK_URL))
    }
    var topRankAt by remember { mutableStateOf(0L) }
    // ④ 已装状态快照：安装成功后 reloadTick++ 触发重读（MCP/皮肤/侧栏三个 store）
    var reloadTick by remember { mutableStateOf(0) }

    // ⑦ 元数据补全（2026-11-23 方案 A+B）：审计索引 title/description 全空
    //    （13832 条实证），npm registry 补全描述 + package.json 原文（DshPluginMetaCache）。
    //    metaTick 驱动列表过滤/卡片路由/详情页重算；enrichProgress 显示补全进度。
    var metaTick by remember { mutableStateOf(0) }
    var enrichProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    // 只在「源 URL 集合」变化时重载，避免 lastError 落盘回写 sources 后自触发无限循环。
    val sourceUrls = sources.map { it.url }.toSet()
    LaunchedEffect(sourceUrls) {
        if (sources.isEmpty()) {
            results = emptyMap()
            return@LaunchedEffect
        }
        // 已有缓存内容时静默刷新（不闪 loading），首次进入才显示加载态
        if (results.isEmpty()) busy = true
        val next = HashMap<String, DshPluginIndex.Result>()
        val errs = HashMap<String, String?>()
        val loadedAt = HashMap<String, Long>()
        withContext(Dispatchers.IO) {
            sources.forEach { src ->
                val o = loadIndexUrl(ctx, src.url, src.lastLoadedAt)
                next[src.url] = o.result
                errs[src.url] = o.err
                loadedAt[src.url] = o.loadedAt
            }
        }
        val updated = sources.map { src ->
            src.copy(lastError = errs[src.url], lastLoadedAt = loadedAt[src.url] ?: 0L)
        }
        DshIndexSourceStore.save(ctx, updated)
        sources = updated
        next.forEach { (u, r) -> DshIndexMemCache.put(u, r) }
        results = next
        busy = false
    }

    // 精选榜单：固定 URL，与索引源共用同一套缓存/协商/回退策略（loadIndexUrl）。
    LaunchedEffect(Unit) {
        val o = loadIndexUrl(ctx, DshPluginCenterSupport.TOP_RANK_URL, topRankAt)
        DshIndexMemCache.put(DshPluginCenterSupport.TOP_RANK_URL, o.result)
        topRank = o.result
        topRankAt = o.loadedAt
    }

    // 方案 A：npm 描述批量补全（2026-11-23，并发 8，内存+磁盘缓存，只拉内存里没有的；
    // 失败条目记负缓存不重试）。onProgress 每 50 条推进 metaTick，
    // 让列表过滤/卡片安装钮/描述行在补全过程中逐步亮起。
    //
    // 2026-12-18 分类改版：**把 top-rank 精选榜的插件一并纳入补全**——精选卡现在按
    // Lab 通道归属过滤/显示图标，若只补主索引，选中某个通道时精选区会「空的」
    // （榜单插件没清单 ⇒ 判不出通道）。榜单条目与主索引同源，重复项由 enrichBatch 去重。
    //
    // ⚠️ key 必须含 topRank 的就绪状态：榜单是**异步**拉到的，只按 sourceUrls 做 key
    // 会在榜单到位前就把补全跑完，榜单插件永远补不上（enrichBatch 有负缓存，
    // 补完的不会重试）。topRankReady 翻转 ⇒ 补全再跑一轮（已缓存的跳过，代价极小）。
    val topRankReady = topRank is DshPluginIndex.Result.Ok
    LaunchedEffect(sourceUrls, topRankReady) {
        if (results.isEmpty()) return@LaunchedEffect
        val all = results.values
            .filterIsInstance<DshPluginIndex.Result.Ok>()
            .flatMap { it.index.plugins }
        val topPlugins = (topRank as? DshPluginIndex.Result.Ok)?.index?.plugins ?: emptyList()
        DshPluginMetaCache.enrichBatch(ctx, all + topPlugins) { done, total ->
            enrichProgress = done to total
            metaTick++
        }
        enrichProgress = null
        metaTick++
    }

    // ④ 已装通道快照（小数据，安装成功后随 reloadTick 重读一次）：
    // MCP 配置 id 即 McpTarballInstaller.serverId(包名)；dsh MCP 的已装版本在解包目录 package.json 里。
    val mcpAll = remember(reloadTick) { McpServerStore.load(ctx) }
    val mcpIds = remember(mcpAll) { mcpAll.map { it.id }.toSet() }
    val mcpVersionById = remember(mcpAll) {
        mcpAll
            .filter { it.id.startsWith("mcp-dsh-") }
            .associate { it.id to McpTarballInstaller.installedVersion(ctx, it.id) }
    }
    // 桌宠皮肤 / 侧栏区块的落盘 source 都是 `pkg@ver`（DshPetSkinImporter / DshSidePanelImporter）
    val pkgSources = remember(reloadTick) {
        (PetSkinStore.list(ctx).map { it.source } + SidePanelSectionStore.list(ctx).mapNotNull { it.source } +
            WallpaperStore.list(ctx).map { it.source }).toSet()
    }
    // 宿主半插件台账（2026-12-17 第 2 步 B）：已装页列表、已装状态匹配/更新提示、卸载都读它。
    // 台账在 filesDir（稳定），不随共享盘公共/私有降级切换"丢件"。
    val hostPlugins = remember(reloadTick) { DshHostPluginStore.load(ctx) }
    val hostVersions: Map<String, String?> = remember(hostPlugins) {
        hostPlugins.associate { it.pkgName to it.version.takeIf(String::isNotBlank) }
    }

    // 🚨 内存护栏：索引动辄 1.5 万条。过滤结果只随「结果/查询/源集合/开关/类型」变化重算一次；
    // 列表本体交给下面的 LazyColumn 懒加载——绝不 forEach 全量组合，否则十几万个
    // Compose 节点会瞬间吃光 256MB 堆（真机 OOM 实证）。
    // 元数据补全 hint（2026-11-23 方案 A）：审计索引描述全空 → npm registry 补全。
    val metaHint: (DshPluginIndex.Plugin) -> String? =
        { DshPluginMetaCache.cached(ctx, it.name)?.description }
    // L0 清单翻译（2026-12-16 用户拍板「不支持的就不要显示」）：支持判定的唯一入口是
    // DshPluginCenterSupport.supportOf——有清单读清单字段，没清单退回索引线索。
    // 不支持 Lab 七条通道（MCP/技能/桌宠/侧栏/壁纸/主题/宿主插件）的插件**不出现在列表里**。
    val supportOf: (DshPluginIndex.Plugin) -> DshPluginCenterSupport.Support = { p ->
        DshPluginCenterSupport.supportOf(p, DshPluginMetaCache.cached(ctx, p.name))
    }
    // 通道归属表（2026-12-18 分类改版）：插件名 → (Lab 安装通道, 判定依据)。
    // 与列表过滤**共用** supportOf（唯一判定入口），杜绝两套口径打架。
    // ⚠️ 只算「可装」插件——不支持的不出现在列表里，也就不该占通道计数。
    // 一次遍历同时产出通道与依据：判定依据要区分「清单核验」与「索引线索」，
    // 两者都进同一个 map，避免后面再回头反查插件（那是 O(n×m)）。
    val channelByName = remember(results, sourceUrls, metaTick) {
        val map = HashMap<String, DshPluginCenterSupport.ChannelAssignment>()
        sources.forEach { src ->
            val ok = results[src.url] as? DshPluginIndex.Result.Ok
            ok?.index?.plugins?.forEach { p ->
                val s = supportOf(p)
                if (s.supported) map[p.name] = DshPluginCenterSupport.ChannelAssignment(s.route.target, s.basis)
            }
        }
        map
    }
    val filteredBySource = remember(results, query, sourceUrls, selectedChannel, channelByName) {
        val q = query.trim().lowercase()
        sources.associate { src ->
            val ok = results[src.url] as? DshPluginIndex.Result.Ok
            val all = ok?.index?.plugins ?: emptyList()
            val matched = all.filter { p ->
                (q.isBlank() || listOfNotNull(
                    p.name, p.author, p.title?.display("zh"), p.description?.display("zh"),
                    metaHint(p),
                ).any { it.contains(q, ignoreCase = true) }) &&
                    (selectedChannel == null || channelByName[p.name]?.target == selectedChannel)
            }
            src.url to matched
        }
    }

    // ① 通道 chips（2026-12-18）：按 Lab 七通道聚合，条数 = 该通道下的可装插件数。
    //    固定语义顺序（不按条数排）——条数会随清单补全增长，动态排序会让 chip 搬家。
    //    exact=false 表示计数含索引线索猜测的部分（如实标注，不假装是定论）。
    val channelChips = remember(channelByName) {
        DshPluginCenterSupport.channelChips(channelByName.values.toList())
    }

    // ⑥ 精选榜单的通道归属（2026-12-18 分类改版）：top-rank 索引的 metadata.category
    //    是榜单名（stars/npm-week…）不是功能分类，精选卡要按**包名**从功能索引
    //    反查 Lab 通道——既让精选图标显示通道图标，也让精选区跟随通道筛选。
    val featuredChannelByName = remember(channelByName) { channelByName }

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
            // 版头 Box（zIndex(1f)：搜索悬浮栏 offset 越出 Box 边界伸进内容区，
            // 不提升绘制层级会被后声明的内容 Box 整个盖住——表现为「透明」）
            Box(Modifier.fillMaxWidth().zIndex(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Rokid",
                            color = BrewCoral,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 4.sp,
                        )
                        Text(
                            text = " Lab",
                            color = BrewCyan,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 4.sp,
                        )
                        Text(
                            text = stringResource(R.string.plugin_center_title),
                            color = BrewMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(start = 10.dp),
                        )
                    }
                    // 右上双图标（2026-11-23 设计稿）：🔍 弹出搜索框 / ⚙ 进设置（管理源+已装）
                    //（2026-11-23 修：删掉多余的 weight Spacer——它把版头劈成两半，字标被挤到换行）
                    IconButton(onClick = {
                        searchOpen = !searchOpen
                        if (!searchOpen) query = ""
                    }) {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = stringResource(R.string.plugin_center_search),
                            tint = BrewChat,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    IconButton(onClick = { tab = 2 }) {
                        Icon(
                            Icons.Outlined.Settings,
                            contentDescription = stringResource(R.string.plugin_center_sources_title),
                            tint = BrewChat,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                // 悬浮搜索栏（2026-11-23 五改）：从内容层上移到版头 Box 内，TopEnd +
                // offset 下移 47dp——正好贴在 🔍 图标正下方，不再隔着一整行提示文字
                if (searchOpen && tab == 0) {
                    val focusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focusRequester.requestFocus() }
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(y = 47.dp)
                            .width(240.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(BrewBg)
                            .border(1.dp, BrewBorder, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.Search, null, tint = BrewMuted, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.weight(1f)) {
                            if (query.isEmpty()) {
                                Text(
                                    stringResource(R.string.plugin_center_search),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = TextStyle(color = BrewTextBright, fontSize = 12.sp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = null,
                            tint = BrewMuted,
                            modifier = Modifier
                                .size(14.dp)
                                .clip(CircleShape)
                                .clickable {
                                    searchOpen = false
                                    query = ""
                                },
                        )
                    }
                }
            }
            // 系统返回键：子页（已装/设置）先退回首页
            BackHandler(enabled = tab != 0) { tab = 0 }
            Text(
                text = stringResource(R.string.plugin_center_hint),
                color = BrewMuted,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // 方案 A 补全进度（2026-11-23）：后台拉 npm 描述时轻提示，完成后消失
            enrichProgress?.let { (done, total) ->
                Text(
                    text = stringResource(R.string.plugin_center_meta_progress, done, total),
                    color = BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Spacer(Modifier.height(10.dp))

            // 内容层 + 悬浮搜索（2026-11-23 五改）：搜索栏不再挤占布局（此前弹出让
            // 整个列表下坠一截），改为叠在内容层右上角——Box 覆盖层不占布局空间。
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxSize()) {

            // 安装状态行（2026-11-24）：下载中常驻显示「正在连接哪个源 / 已下载多少 /
            // 失败换源原因」，否则隐藏
            installStatus?.let { status ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = BrewChat)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = status,
                        color = BrewMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // ⑤ 类型 Tab 已移除（2026-12-16）：它展示的不是插件真实分类，而是
            //    PluginClassifier 按包名/描述关键词猜的「安装通道」（MCP/技能/桌宠…），
            //    与索引自带的 16 类真实分类 chips 重复且互相打架。分类现统一走 chips；
            //    「安装通道」作为功能说明留在卡片类型签与详情页，不作一级分类维度。

            // 🚨 必须 LazyColumn：默认源 1.5 万条，Column + forEach 会全量组合导致 OOM。
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (tab == 0) {
                    // ① 通道 chips（横向一排，点选过滤；再点一次取消）。
                    //    2026-12-18 分类改版：维度从「dsh 官方 16 类」换成「Lab 七通道」
                    //    （壁纸/主题/桌宠/侧栏/技能/MCP/宿主）——官方 16 类对
                    //    「这东西能装到 Lab 哪儿」零信息量，已降级为卡片 meta 行副标签。
                    //    ⚠️ 通道为空时**整行不渲染**：否则首屏会先摆一条空轨道、
                    //    数据到位后轨道上突然长出 chip，位置跳一下（就是割裂感的另一半）。
                    if (channelChips.isNotEmpty()) {
                        item(key = "chips") {
                            ChannelChipRow(
                                chips = channelChips,
                                selected = selectedChannel,
                                onSelect = {
                                    selectedChannel = if (selectedChannel == it) null else it
                                },
                            )
                            // 口径说明（2026-12-18）：只在有通道计数尚未定论（带 ~）时出现。
                            // 全部核验完成后这行自动消失——不留常驻噪音。
                            if (channelChips.any { !it.exact }) {
                                Text(
                                    stringResource(R.string.plugin_center_channel_hint),
                                    color = BrewMuted,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 12.dp, top = 1.dp, end = 12.dp),
                                )
                            }
                        }
                    }
                    // 首屏加载指示（2026-12-18 改版）：**一条**细进度条 + 一行文字。
                    // 旧版是 6 张骨架卡（每卡 3 条线各自独立呼吸 = 18 个动画相位乱闪），
                    // 用户反馈「看着有种割裂感」——改成单一进度条后整屏只有一个律动源，
                    // 内容到位时进度条消失、列表淡入，不再有「一堆砖头各自闪」的噪点。
                    // 已有缓存内容走静默刷新，绝不闪加载态（同 2026-12-14 纪律）。
                    if (busy && results.isEmpty()) {
                        item(key = "first-load") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(0.4f).height(2.dp),
                                    color = BrewChat,
                                    trackColor = BrewBorder,
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    stringResource(R.string.plugin_center_loading),
                                    color = BrewMuted,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                    // ③ 精选榜单（2026-11-23 版一化：Chrome 商店式 2 列网格大卡）：
                    // 榜单顺序 = 榜优先级 + 名次；跟随通道 chips 过滤（2026-12-18 分类改版，
                    // 分类维度从官方 16 类换成 Lab 七通道）——先取 60 条再过滤再截 4 条。
                    val topOk = topRank as? DshPluginIndex.Result.Ok
                    if (topOk != null) {
                        item(key = "featured") {
                            val boards = remember(topOk, featuredChannelByName, selectedChannel, metaTick) {
                                DshPluginCenterSupport
                                    .featured(topOk.index, { p -> supportOf(p).supported }, limit = 60)
                                    .filter { e ->
                                        selectedChannel == null ||
                                            featuredChannelByName[e.plugin.name]?.target == selectedChannel
                                    }
                                    .take(4)
                            }
                            if (boards.isNotEmpty()) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            stringResource(R.string.plugin_center_featured),
                                            color = BrewTextBright,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Spacer(Modifier.weight(1f))
                                        Text(
                                            stringResource(R.string.plugin_center_featured_src),
                                            color = BrewMuted,
                                            fontSize = 10.sp,
                                        )
                                    }
                                    boards.chunked(2).forEach { rowCards ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            rowCards.forEachIndexed { i, e ->
                                                Box(Modifier.weight(1f)) {
                                                    FeaturedCard(
                                                        e,
                                                        channel = featuredChannelByName[e.plugin.name]?.target,
                                                        onClick = { detail = e.plugin },
                                                        onInstall = { route ->
                                                            requestInstall(e.plugin, route)
                                                        },
                                                    )
                                                }
                                            }
                                            // 补位：奇数行末尾占空，保持两列等宽
                                            if (rowCards.size == 1) Spacer(Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        }
                    }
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
                                val rec = remember(p) { DshPluginIndex.recommended(p) }
                                val installed = remember(p, mcpIds, mcpVersionById, pkgSources, hostVersions) {
                                    DshPluginCenterSupport.installedState(
                                        p.name, rec?.version, mcpIds, mcpVersionById, pkgSources, hostVersions,
                                    )
                                }
                                Box(Modifier.padding(horizontal = 12.dp)) {
                                    PluginCard(
                                        p,
                                        installed = installed,
                                        onInstall = { plugin, route -> requestInstall(plugin, route) },
                                        onOpen = { detail = p },
                                    )
                                }
                            }
                        }
                    }
                } else if (tab == 1) {
                    item(key = "installed") {
                        // 已装页（2026-11-22 补全 + 商店化分组卡片）：四类都列出来。
                        // 旧版只列 MCP/技能且**只读**，还是「· 名字」纯文字流；现在每组
                        // 一张圆角卡 + 行式条目。MCP/技能保持只读（各有专门管理页），
                        // 皮肤/区块没有别的管理入口，卸载就在这里给。
                        // remember(reloadTick)：安装成功 reloadTick++ 后快照重读。
                        val servers = remember(reloadTick) { McpServerStore.load(ctx) }
                        val skills = remember(reloadTick) { SkillRegistry.listSkills(ctx) }
                        val skins = remember(reloadTick) { PetSkinStore.list(ctx) }
                        val sections = remember(reloadTick) { SidePanelSectionStore.list(ctx) }
                        // 主题通道（2026-11-24 用户反馈「已安装没有主题」）：配色主题包也在此列出
                        val themes = remember(reloadTick) { runCatching { ThemeStore.list(ctx) }.getOrDefault(emptyList()) }
                        InstalledGroup(stringResource(R.string.plugin_center_installed_mcp, servers.size)) {
                            servers.forEach { InstalledRow(label = it.name) }
                            if (servers.isEmpty()) InstalledEmpty()
                        }
                        InstalledGroup(stringResource(R.string.plugin_center_installed_skill, skills.size)) {
                            skills.forEach { InstalledRow(label = it.name) }
                            if (skills.isEmpty()) InstalledEmpty()
                        }
                        InstalledGroup(stringResource(R.string.plugin_center_installed_theme, themes.size)) {
                            themes.forEach { t ->
                                InstalledRow(label = t.name, onRemove = {
                                    scope.launch {
                                        // 联动删除：主题目录 + 配套壁纸/立绘一并清掉（与美化页签同款语义）
                                        withContext(Dispatchers.IO) { runCatching { ThemeStore.removeBundle(ctx, t) } }
                                        reloadTick++
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_uninstall_ok, t.name),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                })
                            }
                            if (themes.isEmpty()) InstalledEmpty()
                        }
                        InstalledGroup(stringResource(R.string.plugin_center_installed_pet, skins.size)) {
                            skins.forEach { s ->
                                InstalledRow(label = s.name, onRemove = {
                                    scope.launch {
                                        // uninstall 会回默认皮肤（写 snapshot state）⇒ 必须主线程调；
                                        // 皮肤目录就几个小文件，主线程删的开销可忽略；宿主进程/共享盘/
                                        // 私有留底副本一并清，避免孤儿 Node 与旧文件复用（12-14）。
                                        DshPetSkinImporter.uninstall(ctx, s.id)
                                        reloadTick++
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_uninstall_ok, s.name),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                })
                            }
                            if (skins.isEmpty()) InstalledEmpty()
                        }
                        InstalledGroup(stringResource(R.string.plugin_center_installed_side, sections.size)) {
                            sections.forEach { sec ->
                                InstalledRow(label = sec.title, onRemove = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) { SidePanelSectionStore.remove(ctx, sec.id) }
                                        reloadTick++
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_uninstall_ok, sec.title),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                })
                            }
                            if (sections.isEmpty()) InstalledEmpty()
                        }
                        // 宿主半插件（2026-12-17 第 2 步 B）：卸载 = 停翻译器（撤工具/提示词段）
                        // + 删共享盘目录 + 移出台账；没有别的管理页，✕ 就放在这里。
                        InstalledGroup(stringResource(R.string.plugin_center_installed_host, hostPlugins.size)) {
                            hostPlugins.forEach { hp ->
                                InstalledRow(label = hp.name, onRemove = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            DshHostTarballInstaller.uninstall(ctx, hp.id)
                                        }
                                        reloadTick++
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_uninstall_ok, hp.name),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                })
                            }
                            if (hostPlugins.isEmpty()) InstalledEmpty()
                        }
                    }
                } else {
                    // 设置页（2026-11-23 设计稿三改，⚙ 进入）：添加索引源 + 源管理 + 查看已装。
                    // 源状态条复用 SourceBlock（域名 + 状态点 + 移除），与首页同一套。
                    item(key = "sources-title") {
                        Text(
                            stringResource(R.string.plugin_center_sources_title),
                            color = BrewTextBright,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    item(key = "add-source") {
                        Box(Modifier.padding(horizontal = 12.dp)) {
                            ActionPill(
                                label = stringResource(R.string.plugin_center_add_source),
                                container = BrewChat,
                                content = BrewBg,
                                onClick = { addingSource = true },
                            )
                        }
                    }
                    sources.forEach { src ->
                        item(key = "setting-src:${src.url}") {
                            Box(Modifier.padding(horizontal = 12.dp)) {
                                SourceBlock(
                                    url = src.url,
                                    lastError = src.lastError,
                                    loading = busy,
                                    hasResult = results[src.url] is DshPluginIndex.Result.Ok,
                                    onRemove = { sources = DshIndexSourceStore.remove(ctx, src.url) },
                                )
                            }
                        }
                    }
                    item(key = "view-installed") {
                        Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            ActionPill(
                                label = stringResource(R.string.plugin_center_view_installed),
                                container = Color.Transparent,
                                content = BrewChat,
                                border = BrewBorder,
                                onClick = { tab = 1 },
                            )
                        }
                    }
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
                PluginClassifier.Target.WALLPAPER -> stringResource(R.string.plugin_target_wallpaper)
                PluginClassifier.Target.THEME -> stringResource(R.string.plugin_target_theme)
                PluginClassifier.Target.HOST -> stringResource(R.string.plugin_target_host)
                else -> route.target.name
            },
            sourceHint = route.sourceHint.orEmpty(),
            onDismiss = { confirm = null },
            onConfirm = {
                confirm = null
                Log.d("PluginCenter", "confirm install: ${plugin.name} target=${route.target} src=${route.sourceHint}")
                when (route.target) {
                    PluginClassifier.Target.MCP -> {
                        // tarball 一键装（2026-11-22）：下载 npm 包 → 解包 → package.json 定入口 →
                        // 预填 stdioCommand = "node <入口>"。默认停用 + 不信任由 installer 保证，
                        // 确认弹窗已在上面走过（来源坐标展示，不可跳过）——安全不变式不变。
                        if (!importingMcp) {
                            importingMcp = true
                            Toast.makeText(ctx, R.string.plugin_center_mcp_tar_start, Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val rec = DshPluginIndex.recommended(plugin)
                                val result = McpTarballInstaller.install(
                                    ctx,
                                    plugin.name,
                                    rec?.version.orEmpty(),
                                    rec?.source,
                                    DshPluginCenterSupport.prettyPkgName(plugin.title?.display("zh") ?: plugin.name),
                                    onEvent = { e -> downloadStatusText(ctx, e)?.let { installStatus = it } },
                                )
                                importingMcp = false
                                installStatus = null
                                when (result) {
                                    is McpTarballInstaller.InstallResult.Ok -> {
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(
                                                R.string.plugin_center_mcp_tar_ok,
                                                result.config.name,
                                            ),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        reloadTick++ // 已装状态快照重读
                                        // 2026-11-22 不再跳 MCP 页（用户反馈"像没装上就跳走了"）：
                                        // 留在本页看已装徽章，toast 说明到 MCP 页启用
                                    }
                                    is McpTarballInstaller.InstallResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(
                                            R.string.plugin_center_fail_generic,
                                            localizeFailReason(ctx, result.reason),
                                        ),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            // 忙时反馈（2026-11-24）：此前静默吞点击——「很多时候没反应」主因
                            Toast.makeText(ctx, R.string.plugin_center_busy, Toast.LENGTH_SHORT).show()
                        }
                    }
                    PluginClassifier.Target.SKILL -> {
                        // 技能直装（2026-11-22）：下载 npm/git 包 → DshSkillTarballInstaller
                        // 过滤技能文件（SKILL.md + md/脚本附件）重打包 → SkillRegistry.installFromZip
                        // 既有校验管线落盘。确认弹窗已走过来源坐标展示；包内没有合法 SKILL.md
                        // 时如实失败（索引层 SKILL 线索只有 LOW 置信，下载后验真才算数）。
                        if (!importingSkill) {
                            importingSkill = true
                            Toast.makeText(ctx, R.string.plugin_center_skill_tar_start, Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val rec = DshPluginIndex.recommended(plugin)
                                val result = DshSkillTarballInstaller.install(
                                    ctx,
                                    plugin.name,
                                    rec?.version.orEmpty(),
                                    rec?.source,
                                    onEvent = { e -> downloadStatusText(ctx, e)?.let { installStatus = it } },
                                )
                                importingSkill = false
                                installStatus = null
                                when (result) {
                                    is DshSkillTarballInstaller.InstallResult.Ok -> {
                                        // P2-F：多技能包如实报数量，不再用首个成功冒充全部成功。
                                        val msg = buildString {
                                            append(ctx.getString(R.string.plugin_center_skill_tar_ok, result.skillName))
                                            if (result.installedCount > 1) {
                                                append(ctx.getString(
                                                    R.string.plugin_center_skill_tar_ok_count,
                                                    result.installedCount,
                                                ))
                                            }
                                            if (result.failedCount > 0) {
                                                append(ctx.getString(
                                                    R.string.plugin_center_skill_tar_partial,
                                                    result.failedCount,
                                                ))
                                            }
                                        }
                                        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                                        reloadTick++ // 已装技能清单快照重读
                                    }
                                    is DshSkillTarballInstaller.InstallResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_fail_generic, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            Toast.makeText(ctx, R.string.plugin_center_busy, Toast.LENGTH_SHORT).show()
                        }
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
                                    DshPluginCenterSupport.prettyPkgName(plugin.title?.display("zh") ?: plugin.name),
                                    onEvent = { e -> downloadStatusText(ctx, e)?.let { installStatus = it } },
                                )
                                importingSkin = false
                                installStatus = null
                                when (result) {
                                    is PetSkinStore.ImportResult.Ok -> {
                                        // 换装已生效（importer 内 setActive）；提示装了哪个
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_pet_ok, result.skin.name),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        reloadTick++ // 已装状态快照重读
                                    }
                                    is PetSkinStore.ImportResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_pet_fail, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            Toast.makeText(ctx, R.string.plugin_center_busy, Toast.LENGTH_SHORT).show()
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
                                    DshPluginCenterSupport.prettyPkgName(plugin.title?.display("zh") ?: plugin.name),
                                    slotLineLabel = { slots ->
                                        ctx.getString(R.string.dsh_side_slots_line, slots)
                                    },
                                    noteLine = ctx.getString(R.string.dsh_side_note),
                                    runnableNote = ctx.getString(R.string.dsh_side_note_runnable),
                                    onEvent = { e -> downloadStatusText(ctx, e)?.let { installStatus = it } },
                                )
                                importingSection = false
                                installStatus = null
                                when (result) {
                                    is SidePanelSectionStore.ImportResult.Ok -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_sidebar_ok, result.section.title),
                                        Toast.LENGTH_LONG,
                                    ).show().also { reloadTick++ } // 已装状态快照重读
                                    is SidePanelSectionStore.ImportResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_sidebar_fail, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            Toast.makeText(ctx, R.string.plugin_center_busy, Toast.LENGTH_SHORT).show()
                        }
                    }
                    PluginClassifier.Target.WALLPAPER -> {
                        // 壁纸提取（2026-11-23）：下载 npm 包 → TarReader 提图片资产 →
                        // 真图校验 → dsh_wallpapers 落盘 + 首张设为聊天背景。
                        // ⚠️ 全程不执行包内任何代码（提取器边界见 DshWallpaperImporter）。
                        if (!importingWallpaper) {
                            importingWallpaper = true
                            Toast.makeText(ctx, R.string.plugin_center_wall_start, Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val rec = DshPluginIndex.recommended(plugin)
                                val result = DshWallpaperImporter.importFromNpm(
                                    ctx,
                                    plugin.name,
                                    rec?.version.orEmpty(),
                                    rec?.source,
                                    DshPluginCenterSupport.prettyPkgName(plugin.title?.display("zh") ?: plugin.name),
                                    onEvent = { e -> downloadStatusText(ctx, e)?.let { installStatus = it } },
                                )
                                importingWallpaper = false
                                installStatus = null
                                when (result) {
                                    is WallpaperImportResult.Ok -> {
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_wall_ok, result.count),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        reloadTick++
                                    }
                                    is WallpaperImportResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_wall_fail, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            Toast.makeText(ctx, R.string.plugin_center_busy, Toast.LENGTH_SHORT).show()
                        }
                    }
                    PluginClassifier.Target.THEME -> {
                        // 配色提取（2026-11-24）：下载 npm 包 → TarReader 提 CSS 变量 →
                        // 映射 Lab 色板 17 槽位 → dsh_themes 落盘 + 立即激活全局换色。
                        // ⚠️ 全程不执行包内任何代码（解析器边界见 CssThemeParser）。
                        if (!importingTheme) {
                            importingTheme = true
                            Toast.makeText(ctx, R.string.plugin_center_theme_start, Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val rec = DshPluginIndex.recommended(plugin)
                                val result = DshThemeImporter.importFromNpm(
                                    ctx,
                                    plugin.name,
                                    rec?.version.orEmpty(),
                                    rec?.source,
                                    DshPluginCenterSupport.prettyPkgName(plugin.title?.display("zh") ?: plugin.name),
                                    onEvent = { e -> downloadStatusText(ctx, e)?.let { installStatus = it } },
                                )
                                importingTheme = false
                                installStatus = null
                                when (result) {
                                    is ThemeImportResult.Ok -> {
                                        // 主题包 = 一整套（换色 + 配套壁纸/桌宠）：成功 toast 告知附带资产
                                        val msg = buildString {
                                            append(ctx.getString(R.string.plugin_center_theme_ok, result.name))
                                            if (result.wallpaperCount > 0) {
                                                append(ctx.getString(R.string.plugin_center_theme_ok_walls))
                                            }
                                            result.petSkinName?.let {
                                                append(ctx.getString(R.string.plugin_center_theme_ok_pet, it))
                                            }
                                            // P2-B：主题本体可用但某套资产失败时如实告知，不再静默吞掉。
                                            if (result.assetFailures.isNotEmpty()) {
                                                append(ctx.getString(
                                                    R.string.plugin_center_theme_asset_fail,
                                                    result.assetFailures.size,
                                                ))
                                            }
                                        }
                                        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                                        reloadTick++
                                    }
                                    is ThemeImportResult.Partial -> {
                                        // 兜底（2026-11-24 审计）：无可识别配色但包里有壁纸 → 已按壁纸通道导入
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.plugin_center_theme_wall_only, result.wallpaperCount),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        reloadTick++
                                    }
                                    is ThemeImportResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_theme_fail, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            Toast.makeText(ctx, R.string.plugin_center_busy, Toast.LENGTH_SHORT).show()
                        }
                    }
                    PluginClassifier.Target.HOST -> {
                        // 宿主半插件直装（2026-12-17 第 2 步 B）：下载 npm/git 包 → 校验
                        // dsh.bundle.patch + 挂载行 + 宿主入口 → 原子换入共享盘 dsh-plugins/<id>
                        // → 记台账 → 拉起翻译器（工具接进 ToolRegistry 默认关、调用仍过审批）。
                        // 装上但翻译器没拉起来（容器/Node 未装等）如实告知原因，不假装成功。
                        if (!importingHost) {
                            importingHost = true
                            Toast.makeText(ctx, R.string.plugin_center_host_start, Toast.LENGTH_SHORT).show()
                            scope.launch {
                                val rec = DshPluginIndex.recommended(plugin)
                                val result = DshHostTarballInstaller.install(
                                    ctx,
                                    plugin.name,
                                    rec?.version.orEmpty(),
                                    rec?.source,
                                    DshPluginCenterSupport.prettyPkgName(plugin.title?.display("zh") ?: plugin.name),
                                    onEvent = { e -> downloadStatusText(ctx, e)?.let { installStatus = it } },
                                )
                                importingHost = false
                                installStatus = null
                                when (result) {
                                    is DshHostTarballInstaller.InstallResult.Ok -> {
                                        val msg = if (result.started) {
                                            ctx.getString(R.string.plugin_center_host_ok, result.name)
                                        } else {
                                            ctx.getString(
                                                R.string.plugin_center_host_ok_not_running,
                                                result.name,
                                                result.startError.orEmpty(),
                                            )
                                        }
                                        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                                        reloadTick++ // 已装台账快照重读
                                    }
                                    is DshHostTarballInstaller.InstallResult.Fail -> Toast.makeText(
                                        ctx,
                                        ctx.getString(R.string.plugin_center_host_fail, localizeFailReason(ctx, result.reason)),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            Toast.makeText(ctx, R.string.plugin_center_busy, Toast.LENGTH_SHORT).show()
                        }
                    }
                    else -> Unit // 其余目标不给安装按钮，这里是兜底
                }
            },
        )
    }

    // ② 插件详情二级页：全屏覆盖层，从卡片/精选卡点入
    val detailPlugin = detail
    if (detailPlugin != null) {
        val rec = remember(detailPlugin) { DshPluginIndex.recommended(detailPlugin) }
        val installed = remember(detailPlugin, mcpIds, mcpVersionById, pkgSources, hostVersions) {
            DshPluginCenterSupport.installedState(
                detailPlugin.name, rec?.version, mcpIds, mcpVersionById, pkgSources, hostVersions,
            )
        }
        PluginDetailPage(
            plugin = detailPlugin,
            channel = featuredChannelByName[detailPlugin.name]?.target,
            installed = installed,
            metaTick = metaTick,
            onMetaChanged = { metaTick++ },
            onDismiss = { detail = null },
            onInstall = { route -> requestInstall(detailPlugin, route) },
        )
    }
}

/**
 * 失败原因本地化：只消费 [DshImportErrors] 给出的机读 code，不再用 contains 猜英文串
 * （旧写法里 "no package.json" 与 "entry"、"oversize" 与 "too large" 会跨类型误命中）。
 * UNKNOWN 才落到带原始串的兜底，原文同时保留给排查。
 */
private fun localizeFailReason(ctx: android.content.Context, reason: String): String {
    val failure = DshImportErrors.classify(reason)
    return when (failure.code) {
        DshImportErrorCode.NO_IMAGE -> ctx.getString(R.string.plugin_center_fail_no_image)
        DshImportErrorCode.NO_WALLPAPER -> ctx.getString(R.string.plugin_center_fail_no_wallpaper)
        DshImportErrorCode.NO_THEME_VARS -> ctx.getString(R.string.plugin_center_theme_fail_no_vars)
        DshImportErrorCode.NO_CLIENT -> ctx.getString(R.string.plugin_center_side_fail_no_client)
        DshImportErrorCode.NO_SLOT -> ctx.getString(R.string.plugin_center_side_fail_no_slot)
        DshImportErrorCode.NO_MANIFEST -> ctx.getString(R.string.plugin_center_side_fail_no_manifest)
        DshImportErrorCode.NO_SKILL -> ctx.getString(R.string.plugin_center_skill_fail_no_skill)
        DshImportErrorCode.SKILL_TOO_LARGE -> ctx.getString(R.string.plugin_center_skill_fail_too_large)
        DshImportErrorCode.NO_ENTRY -> ctx.getString(R.string.plugin_center_mcp_fail_no_entry)
        DshImportErrorCode.NO_HOST_ENTRY -> ctx.getString(R.string.plugin_center_host_fail_no_entry)
        DshImportErrorCode.NOT_FOUND -> ctx.getString(R.string.plugin_center_fail_not_found)
        DshImportErrorCode.TOO_LARGE -> ctx.getString(R.string.plugin_center_fail_too_large)
        DshImportErrorCode.TIMEOUT -> ctx.getString(R.string.plugin_center_fail_timeout)
        DshImportErrorCode.UNREACHABLE -> ctx.getString(R.string.plugin_center_fail_unreachable)
        DshImportErrorCode.UNKNOWN -> ctx.getString(R.string.plugin_center_fail_generic, failure.detail)
    }
}

/**
 * 下载事件 → 状态行文案（2026-11-24 对齐 DSH 安装详情）：TRYING/PROGRESS/FALLBACK
 * 更新常驻状态行（当前源 / 已下载字节 / 失败换源原因），DONE 返回 null——结果
 * toast 已足够，状态行随导入结束隐藏。
 */
private fun downloadStatusText(ctx: android.content.Context, e: DshDownloadEvent): String? = when (e.phase) {
    DshDownloadPhase.TRYING -> ctx.getString(R.string.plugin_center_dl_trying, e.source)
    DshDownloadPhase.PROGRESS -> ctx.getString(R.string.plugin_center_dl_progress, e.source, humanBytes(e.bytes))
    DshDownloadPhase.FALLBACK -> ctx.getString(
        R.string.plugin_center_dl_fallback,
        e.source,
        briefFailReason(ctx, e.error.orEmpty()),
    )
    DshDownloadPhase.DONE -> null
}

/** 字节人性化：≥1MB 显示一位小数 MB，否则 KB。 */
private fun humanBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1fMB", bytes / 1024.0 / 1024.0)
    else -> "${bytes / 1024}KB"
}

/**
 * 下载层失败原因压缩：与 [localizeFailReason] 共用同一个机读错误码层，这里只消费
 * 网络层 code（超时/不可达/404），塞进 FALLBACK 状态行短句；未知模式落兜底文案。
 */
private fun briefFailReason(ctx: android.content.Context, error: String): String {
    if (error.isBlank()) return ctx.getString(R.string.plugin_center_fail_unknown)
    val failure = DshImportErrors.classify(error)
    return when (failure.code) {
        DshImportErrorCode.TIMEOUT -> ctx.getString(R.string.plugin_center_fail_timeout)
        DshImportErrorCode.UNREACHABLE -> ctx.getString(R.string.plugin_center_fail_unreachable)
        DshImportErrorCode.NOT_FOUND -> ctx.getString(R.string.plugin_center_fail_not_found)
        else -> ctx.getString(R.string.plugin_center_fail_generic, failure.detail)
    }
}

/**
 * 索引源状态条（2026-11-22 商店化）：单行——状态点 + 域名 + 移除。
 * 旧版把搜索框和错误长文都塞在源头上（多源时搜索框重复出现），搜索已收拢为全局。
 * 2026-12-16：「已隐藏 N 个」提示随「显示全部」一起撤下——不支持的插件不出现在中心里，
 * 也不需要用「你还有 N 条看不到」去勾起用户。
 */
@Composable
private fun SourceBlock(
    url: String,
    lastError: String?,
    loading: Boolean,
    hasResult: Boolean,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            loading || lastError != null -> BrewAmber
                            hasResult -> BrewSuccess
                            else -> BrewMuted
                        },
                    ),
            )
            Spacer(Modifier.size(6.dp))
            Text(
                text = url,
                color = BrewMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                stringResource(R.string.plugin_center_remove),
                color = BrewAmber,
                fontSize = 11.sp,
                modifier = Modifier
                    .clickable(onClick = onRemove)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        val err = lastError
        if (loading) {
            Text(stringResource(R.string.plugin_center_loading), color = BrewAmber, fontSize = 10.sp)
        }
        if (err != null) {
            Text(
                stringResource(R.string.plugin_center_index_error, err),
                color = BrewAmber,
                fontSize = 10.sp,
            )
        }
    }
}

/**
 * 插件卡片（2026-11-22 商店化）：头像 + 标题/描述/元信息 + 尾随安装药丸，点卡进详情页。
 * 旧版七八行碎文本（作者行/信任行/已装行/路由三行各自成行）是大坝溃堤的视觉噪音来源；
 * 商店行（App Store/Play 同款）只保留：标题、一行元信息、一行描述、最多一条徽标，
 * 操作收敛为右上角一枚实心药丸。
 */
@Composable
private fun PluginCard(
    plugin: DshPluginIndex.Plugin,
    installed: DshPluginCenterSupport.InstalledState?,
    onInstall: (DshPluginIndex.Plugin, PluginClassifier.Route) -> Unit,
    onOpen: (DshPluginIndex.Plugin) -> Unit,
) {
    // 方案 A/B（2026-11-23）：卡片路由随补全缓存刷新——peek 的 Meta 对象作 remember key，
    // npm 清单到位后支持判定/安装钮随之刷新（2026-12-16：改走统一的 supportOf 清单判定）
    val cardMeta = DshPluginMetaCache.peek(plugin.name)
    val support = remember(plugin, cardMeta) { DshPluginCenterSupport.supportOf(plugin, cardMeta) }
    val route = support.route
    val rec = remember(plugin) { DshPluginIndex.recommended(plugin) }
    val installable = support.supported
    // A0：兼容结论由纯函数给出；卡片只显示异常态，详情始终显示（见 showCompatBadge 注释）
    val compatBadge = remember(plugin) {
        DshPluginCenterSupport.compatInfo(plugin)
            ?.takeIf { DshPluginCenterSupport.showCompatBadge(it) }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BrewPanel)
            .clickable { onOpen(plugin) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 头像（2026-12-18 分类改版）：优先显示**通道图标**——一眼看出这插件装成什么
        // （壁纸/侧栏/主题…）。官方 16 类图标降级为兜底（通道判不出来的条目）。
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(BrewInfo.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            val catIcon = DshChannelSupport.icon(route.target)
                ?: DshCategorySupport.icon(plugin.category)
            if (catIcon != null) {
                Icon(catIcon, contentDescription = null, tint = BrewInfo, modifier = Modifier.size(20.dp))
            } else {
                Text(
                    text = (plugin.title?.display("zh") ?: plugin.name).take(1).uppercase(),
                    color = BrewChat,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.size(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = plugin.title?.display("zh") ?: plugin.name,
                    color = BrewTextBright,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // 类型签（2026-11-23 demo 对齐）：仅四条可装通道显示，色随通道
                when (route.target) {
                    PluginClassifier.Target.MCP -> TypeTag(R.string.plugin_type_mcp, BrewCyan)
                    PluginClassifier.Target.SKILL -> TypeTag(R.string.plugin_type_skill, BrewSuccess)
                    PluginClassifier.Target.PET_SKIN -> TypeTag(R.string.plugin_type_pet, BrewWarning)
                    PluginClassifier.Target.SIDEBAR -> TypeTag(R.string.plugin_type_sidebar, BrewPurple)
                    PluginClassifier.Target.WALLPAPER -> TypeTag(R.string.plugin_type_wallpaper, BrewCoral)
                    PluginClassifier.Target.THEME -> TypeTag(R.string.plugin_type_theme, BrewMagenta)
                    PluginClassifier.Target.HOST -> TypeTag(R.string.plugin_type_host, BrewInfo)
                    else -> {}
                }
            }
            // 一行元信息：作者 · 官方分类 · ★热度 · 版本（取代旧的作者行+元信息行两行碎文本）
            val meta = buildList {
                plugin.author?.let { add(it) }
                // 官方 16 类（2026-12-18 分类改版后降级为副标签）：它回答的是
                // 「这插件在 dsh 生态里属哪类业务」，不再是主分类维度，但信息不丢。
                // 放在括号里与作者/热度区分层级——主分类（通道）已在标题旁类型签显示。
                plugin.category?.let { c ->
                    val res = DshCategorySupport.labelRes(c)
                    add("（${if (res != null) stringResource(res) else c}）")
                }
                plugin.sortValues["stars"]?.let { add("★ ${formatCount(it)}") }
                rec?.let { add(it.version) }
            }
            if (meta.isNotEmpty()) {
                Text(
                    meta.joinToString(" · "),
                    color = BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            plugin.description?.display("zh")?.let { desc ->
                Text(
                    desc,
                    color = BrewMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            // 徽标行（2026-11-23 用户反馈撤下「社区/官方/未验证」tier——全是启发式推断、
            // 每个卡都写「社区」毫无信息量）。A0 的兼容徽标不同：它是版本契约判定而非身份
            // 猜测，且只在异常态出现；判不出来一律显式「未验证」。
            compatBadge?.let { c ->
                Text(
                    stringResource(compatLabelRes(c.state)),
                    color = compatColor(c.state),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            val updateText = installed?.takeIf { it.updateAvailable }?.let {
                rec?.let { r -> stringResource(R.string.plugin_center_update_badge, r.version) }
            }
            updateText?.let {
                Text(
                    it,
                    color = BrewWarning,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Spacer(Modifier.size(8.dp))
        // 尾随安装控件：安装实心药丸 / 更新警示药丸 / 已装描边药丸；不可装不给按钮（点卡看详情）
        when {
            !installable -> {}
            installed?.updateAvailable == true ->
                ActionPill(
                    label = stringResource(R.string.plugin_center_update_short),
                    container = BrewWarning,
                    content = BrewBg,
                    onClick = { onInstall(plugin, route) },
                )
            installed != null ->
                ActionPill(
                    label = stringResource(R.string.plugin_center_installed_short),
                    container = Color.Transparent,
                    content = BrewSuccess,
                    border = BrewSuccess,
                    onClick = null,
                )
            else ->
                ActionPill(
                    label = stringResource(R.string.plugin_center_install),
                    container = BrewChat,
                    content = BrewBg,
                    onClick = { onInstall(plugin, route) },
                )
        }
    }
}

// ── A0 版本兼容徽标：三态 → 文案/颜色映射 ─────────────────────────────
// 与已撤下的「社区/官方」信任徽章不同：兼容态静默，只在明确不兼容/判不出来时出现。
private fun compatLabelRes(state: DshPluginCenterSupport.CompatState): Int = when (state) {
    DshPluginCenterSupport.CompatState.COMPATIBLE -> R.string.plugin_center_compat_ok
    DshPluginCenterSupport.CompatState.INCOMPATIBLE -> R.string.plugin_center_compat_incompatible
    DshPluginCenterSupport.CompatState.UNVERIFIED -> R.string.plugin_center_compat_unverified
}

private fun compatColor(state: DshPluginCenterSupport.CompatState): Color = when (state) {
    DshPluginCenterSupport.CompatState.COMPATIBLE -> BrewSuccess
    DshPluginCenterSupport.CompatState.INCOMPATIBLE -> BrewCoral
    DshPluginCenterSupport.CompatState.UNVERIFIED -> BrewAmber
}

private fun compatEvidenceRes(evidence: DshVersionCompat.Evidence): Int = when (evidence) {
    DshVersionCompat.Evidence.RUNTIME_PROBE -> R.string.plugin_center_evidence_runtime
    DshVersionCompat.Evidence.STATIC_CONTRACT -> R.string.plugin_center_evidence_static
    DshVersionCompat.Evidence.UNVERIFIED -> R.string.plugin_center_evidence_unverified
}

/**
 * 阶段 D：能力授予结论的文案与配色。
 *
 * BRIDGED（2026-11-24 新增档）= 「Lab 有承载，接线即可」——用成功绿而非警告色：
 * 这类插件在 Lab 里**是能真正干活的**，旧版把它们一律标红是低估了 Lab。
 */
private fun capGrantRes(grant: DshCapabilities.Grant): Int = when (grant) {
    DshCapabilities.Grant.GRANTED -> R.string.plugin_center_caps_granted
    DshCapabilities.Grant.WIRED -> R.string.plugin_center_caps_wired
    DshCapabilities.Grant.BRIDGED -> R.string.plugin_center_caps_bridged
    DshCapabilities.Grant.PARTIAL -> R.string.plugin_center_caps_partial
    DshCapabilities.Grant.GATED -> R.string.plugin_center_caps_gated
    DshCapabilities.Grant.DENIED -> R.string.plugin_center_caps_denied
}

private fun capGrantColor(grant: DshCapabilities.Grant): Color = when (grant) {
    DshCapabilities.Grant.GRANTED -> BrewSuccess
    DshCapabilities.Grant.WIRED -> BrewSuccess
    DshCapabilities.Grant.BRIDGED -> BrewInfo
    DshCapabilities.Grant.PARTIAL -> BrewWarning
    DshCapabilities.Grant.GATED -> BrewInfo
    DshCapabilities.Grant.DENIED -> BrewCoral
}

/** 商店行尾随药丸：实心（可点）或描边（纯状态展示）。 */
/** 类型小色签（2026-11-23）：全宽卡标题旁的通道徽章，色随安装通道。 */
@Composable
private fun TypeTag(labelRes: Int, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(start = 6.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        Text(
            stringResource(labelRes),
            color = color,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ActionPill(
    label: String,
    container: Color,
    content: Color,
    border: Color? = null,
    onClick: (() -> Unit)?,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(13.dp))
            .background(container)
            .then(
                if (border != null) {
                    Modifier.border(1.dp, border, RoundedCornerShape(13.dp))
                } else {
                    Modifier
                },
            )
            .then(
                if (onClick != null) {
                    Modifier.clickable(onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(label, color = content, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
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

/**
 * 已装分组卡：小标题（计数）+ 圆角卡容器。
 * 条目行只对**没有别的管理入口**的类型给 ✕ 卸载（桌宠皮肤 / 侧栏区块——
 * MCP 有启停/信任治理页、技能有启停页，不在这里重复半套治理）。
 */
@Composable
private fun InstalledGroup(header: String, content: @Composable ColumnScope.() -> Unit) {
    Text(
        header,
        color = BrewMuted,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(BrewPanel)
            .border(1.dp, BrewBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 4.dp),
        content = content,
    )
}

@Composable
private fun InstalledEmpty() {
    Text(
        stringResource(R.string.plugin_center_installed_empty),
        color = BrewMuted,
        fontSize = 12.sp,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}

/** 已装条目行：状态点 + 名称；onRemove 非空时尾随 ✕（可卸载）。 */
@Composable
private fun InstalledRow(label: String, onRemove: (() -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(BrewChat.copy(alpha = 0.6f)),
        )
        Spacer(Modifier.size(8.dp))
        Text(
            label,
            color = BrewTextBright,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onRemove != null) {
            Text(
                "✕",
                color = BrewMuted,
                fontSize = 13.sp,
                modifier = Modifier
                    .clickable(onClick = onRemove)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
    }
}

/**
 * 进程级解析缓存（2026-11-23 用户反馈「每次进中心都要加载一次」）：
 * PluginCenterPage 是 Dialog，每次开关整页卸载、remember 全部丢弃；
 * 重读 + 重解析 10MB 索引要好几秒。这里把解析结果按 URL 存进程单例，
 * 重新进页时零等待先展示，后台再按 etag/6h 协商静默刷新。
 * 只存 Ok；Invalid/离线回退不进缓存，失败态每次如实重试。
 */
private object DshIndexMemCache {
    private val map = HashMap<String, DshPluginIndex.Result.Ok>()

    @Synchronized
    fun get(url: String): DshPluginIndex.Result.Ok? = map[url]

    @Synchronized
    fun put(url: String, r: DshPluginIndex.Result) {
        if (r is DshPluginIndex.Result.Ok) map[url] = r
    }
}

/** 单次索引取数结果（结果 + 失败原因 + 时间戳），索引源与精选榜单共用。 */
private class IndexLoad(val result: DshPluginIndex.Result, val err: String?, val loadedAt: Long)

/**
 * 单个索引 URL 的取数（索引源与精选榜单 dsh.so top-rank 共用）。
 * 取数三态（dsh market 同款，2026-11-22）：6h 新鲜期内直接用本地副本；有 etag 走
 * If-None-Match 条件请求（304 续用副本）；网络失败回退上次副本并明确提示——
 * 没有任何副本才是明确失败（Invalid），绝不把「拉不到」冒充成「空市场」。
 */
private suspend fun loadIndexUrl(ctx: android.content.Context, url: String, lastLoadedAt: Long): IndexLoad =
    withContext(Dispatchers.IO) {
        var cached = DshIndexCache.readBody(ctx, url)
        var etag = DshIndexCache.readEtag(ctx, url)
        // P2-C：坏正文不配 304 复用。有 etag 时先验本地副本能解析；坏则连 etag
        // 一起清掉，强制全量重拉——否则服务器一 304，坏正文就永久粘在市场里。
        if (etag != null && cached != null &&
            DshPluginIndex.parse(cached) is DshPluginIndex.Result.Invalid
        ) {
            DshIndexCache.purge(ctx, url)
            cached = null
            etag = null
        }
        when (val d = DshIndexCache.decide(System.currentTimeMillis(), lastLoadedAt, cached, etag)) {
            is DshIndexCache.Decision.Cache ->
                // 新鲜期内不刷新时间戳（到期仍会重验）
                IndexLoad(DshPluginIndex.parse(d.body), null, lastLoadedAt)
            DshIndexCache.Decision.Network -> {
                val raw = runCatching {
                    HttpClient.getStringRaw(
                        url,
                        headers = buildMap {
                            put("User-Agent", "RokidLab/1.0 (PluginCenter)")
                            etag?.let { put("If-None-Match", it) }
                        },
                    )
                }.getOrNull()
                when {
                    // 条件请求 304：服务器确认未变，续用副本并刷新时间戳
                    raw?.code == 304 && cached != null ->
                        IndexLoad(DshPluginIndex.parse(cached), null, System.currentTimeMillis())
                    // 404 = 索引已清空（不是错误）：空市场 + 清掉过期副本
                    raw?.code == 404 -> {
                        DshIndexCache.purge(ctx, url)
                        IndexLoad(DshPluginIndex.Result.Empty, null, System.currentTimeMillis())
                    }
                    raw != null && raw.ok -> {
                        val parsed = DshPluginIndex.parse(raw.body)
                        if (parsed is DshPluginIndex.Result.Invalid) {
                            // P2-C：解析失败的 200 绝不写缓存；同时清掉旧副本+etag，
                            // 避免下一次条件请求拿旧 etag 换来 304 继续复用坏正文。
                            DshIndexCache.purge(ctx, url)
                        } else {
                            DshIndexCache.write(ctx, url, raw.headers["etag"], raw.body)
                        }
                        IndexLoad(
                            parsed,
                            (parsed as? DshPluginIndex.Result.Invalid)?.let { "${it.jsonPath}: ${it.reason}" },
                            System.currentTimeMillis(),
                        )
                    }
                    // 网络层失败 / 5xx：有副本回退副本（明确提示），没副本才是明确失败
                    cached != null ->
                        IndexLoad(DshPluginIndex.parse(cached), ctx.getString(R.string.plugin_center_index_cached), lastLoadedAt)
                    else ->
                        IndexLoad(
                            DshPluginIndex.Result.Invalid("$", ctx.getString(R.string.plugin_center_index_unreachable)),
                            null,
                            lastLoadedAt,
                        )
                }
            }
        }
    }

/** 路由建议三行（目标/置信度 + 判定理由 + 来源坐标），卡片与详情页共用。 */
@Composable
private fun RouteLines(route: PluginClassifier.Route, installable: Boolean) {
    Text(
        stringResource(
            R.string.plugin_center_route,
            when (route.target) {
                PluginClassifier.Target.MCP -> stringResource(R.string.plugin_target_mcp)
                PluginClassifier.Target.SKILL -> stringResource(R.string.plugin_target_skill)
                PluginClassifier.Target.PET_SKIN -> stringResource(R.string.plugin_target_pet_skin)
                PluginClassifier.Target.SIDEBAR -> stringResource(R.string.plugin_target_sidebar)
                PluginClassifier.Target.WALLPAPER -> stringResource(R.string.plugin_target_wallpaper)
                PluginClassifier.Target.THEME -> stringResource(R.string.plugin_target_theme)
                PluginClassifier.Target.HOST -> stringResource(R.string.plugin_target_host)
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
}

/**
 * ① 通道 chips 行（2026-12-18 分类改版）：全部 + Lab 七通道（带条数），横向滑动。
 *
 * 条数口径：该通道下**当前可装**的插件数。exact=false（计数含索引线索猜测的部分，
 * 或还有插件没核验完）时在数字后加「~」，如实表示这是**下限**而不是定论——
 * 不用另起一行解释，用户扫一眼就知道这个数还会涨。
 */
@Composable
private fun ChannelChipRow(
    chips: List<DshPluginCenterSupport.ChannelChip>,
    selected: PluginClassifier.Target?,
    onSelect: (PluginClassifier.Target?) -> Unit,
) {
    val total = remember(chips) { chips.sumOf { it.count } }
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
    ) {
        item(key = "all") {
            ChipBox(label = "${stringResource(R.string.plugin_center_cat_all)} $total", selected = selected == null) {
                onSelect(null)
            }
        }
        items(chips, key = { it.target.name }) { c ->
            val res = DshChannelSupport.labelRes(c.target)
            val title = if (res != null) stringResource(res) else c.target.name
            ChipBox(
                label = if (c.exact) "$title ${c.count}" else "$title ~${c.count}",
                icon = DshChannelSupport.icon(c.target),
                selected = selected == c.target,
            ) { onSelect(c.target) }
        }
    }
}

@Composable
private fun ChipBox(
    label: String,
    selected: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) BrewChat.copy(alpha = 0.25f) else BrewPanel)
            .border(1.dp, if (selected) BrewChat else BrewBorder, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = if (selected) BrewChat else BrewMuted, modifier = Modifier.size(13.dp))
                Spacer(Modifier.size(4.dp))
            }
            Text(label, color = if (selected) BrewChat else BrewMuted, fontSize = 12.sp, maxLines = 1)
        }
    }
}

/**
 * ③ 精选大卡（2026-11-23 版一化，Chrome 商店式）：分类 emoji 大图标 +
 * 名称 + 两行简介 + 热度 meta + 尾随安装药丸。点卡进详情，药丸直接走安装确认。
 * （2026-11-23 五改：右上角榜一/精选徽章撤下——用户反馈不需要）
 */
@Composable
private fun FeaturedCard(
    entry: DshPluginCenterSupport.FeaturedEntry,
    channel: PluginClassifier.Target?,
    onClick: () -> Unit,
    onInstall: (PluginClassifier.Route) -> Unit,
) {
    val p = entry.plugin
    // 方案 A（2026-11-23）：peek 的 Meta 对象作为 remember key——补全到位后路由/安装钮随之刷新
    val cardMeta = DshPluginMetaCache.peek(p.name)
    val support = remember(p, cardMeta) { DshPluginCenterSupport.supportOf(p, cardMeta) }
    val route = support.route
    Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(BrewPanelHi.copy(alpha = 0.5f))
                .border(1.dp, BrewBorder, RoundedCornerShape(14.dp))
                .clickable(onClick = onClick)
                .padding(12.dp),
        ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 图标三级兜底（2026-12-18 分类改版）：Lab 通道图标（首选，一眼看出装成什么）
            // → 榜单专属图标 → 标题首字符。top-rank 的 category 是榜单名，不是通道。
            val icon = remember(p, channel, entry.boardKey) {
                DshChannelSupport.icon(channel)
                    ?: DshCategorySupport.topRankIcon(entry.boardKey)
            }
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(BrewInfo.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, tint = BrewInfo, modifier = Modifier.size(24.dp))
                } else {
                    Text(
                        text = (p.title?.display("zh") ?: p.name).take(1).uppercase(),
                        color = BrewChat,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = p.title?.display("zh") ?: p.name,
                color = BrewTextBright,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (entry.board.isNotBlank()) {
            Text(
                entry.board,
                color = BrewChat,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        p.description?.display("zh")?.let { desc ->
            Text(
                desc,
                color = BrewMuted,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        } ?: cardMeta?.description?.let { desc ->
            // 审计索引描述为空 → npm registry 补全的描述兜底（2026-11-23 方案 A）
            Text(
                desc,
                color = BrewMuted,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        val meta = buildList {
            p.sortValues["stars"]?.let { add("★ ${formatCount(it)}") }
            p.sortValues["downloads"]?.let { add("↓ ${formatCount(it)}") }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 6.dp),
        ) {
            if (meta.isNotEmpty()) {
                Text(
                    meta.joinToString("  ·  "),
                    color = BrewMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (support.supported) {
                ActionPill(
                    label = stringResource(R.string.plugin_center_install),
                    container = BrewChat,
                    content = BrewBg,
                    onClick = { onInstall(route) },
                )
            }
        }
    }
        // 2026-11-23 五改：榜单徽章（榜一/精选胶囊）撤下
    }
}

/**
 * ② 插件详情二级页：全屏覆盖层（规则允许的 Dialog 例外）。
 * 商店风 Hero（88dp 分类图标 + 25sp SemiBold 标题 + 珊瑚色分类名 + 版本 pill + 作者，
 * 2026-11-23 对齐应用商店详情页）+ 完整描述 + 已装/可更新 + 主页/仓库链接 +
 * 路由建议 + 大安装按钮 + 版本历史。tier「官方/社区/未验证」信任徽章已撤下——
 * 索引无类型字段，tier 全是启发式推断，展示出来反而误导。
 * A0 新增的「DSH 版本兼容」不是信任推断，而是 engines.dsh 契约判定，带证据级别展示。
 * 主页/仓库只展示不做点击导航（与 SidePanelSection 同一条「纯展示」边界）。
 */
@Composable
private fun PluginDetailPage(
    plugin: DshPluginIndex.Plugin,
    channel: PluginClassifier.Target?,
    installed: DshPluginCenterSupport.InstalledState?,
    metaTick: Int,
    onMetaChanged: () -> Unit = {},
    onDismiss: () -> Unit,
    onInstall: (PluginClassifier.Route) -> Unit,
) {
    val ctx = LocalContext.current
    // 方案 A/B（2026-11-23）：meta = npm 补全的描述 + package.json 原文。
    // 详情页懒探测：内存里还没有该插件的 meta 时拉一次 registry，probeManifest
    // 结果（含负缓存）经 metaTick 触发 route 重算——UNKNOWN 被二级定性后，
    // 可装目标的安装钮直接亮起，桌面独占硬否定照旧隐藏。
    val meta = remember(plugin.name, metaTick) { DshPluginMetaCache.peek(plugin.name) }
    // 支持判定与列表同口径（DshPluginCenterSupport.supportOf：清单优先、索引兜底），
    // 这个页面就是「为什么它出现在中心里」的说明页，所以 route 必须与过滤用的是同一份。
    val support = remember(plugin, meta) { DshPluginCenterSupport.supportOf(plugin, meta) }
    val route = support.route
    val rec = remember(plugin) { DshPluginIndex.recommended(plugin) }
    // A0：详情页无条件展示兼容结论（含兼容态与证据级别），卡片只展示异常态
    val compat = remember(plugin) { DshPluginCenterSupport.compatInfo(plugin) }
    val installable = support.supported
    LaunchedEffect(plugin.name) {
        if (meta == null && plugin.versions.firstOrNull()?.source is DshPluginIndex.Source.Npm) {
            DshPluginMetaCache.probeManifest(ctx, plugin)
            onMetaChanged()
        }
    }
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd", Locale.US) }
    // 图标三级兜底（2026-12-18 分类改版）：Lab 通道图标（首选）→ 官方 16 类图标 → 标题首字符
    val heroIcon = remember(plugin, channel) {
        DshChannelSupport.icon(channel) ?: DshCategorySupport.icon(plugin.category)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BrewBg)
                .padding(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss) {
                    Text(
                        stringResource(R.string.plugin_center_detail_back),
                        color = BrewChat,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    plugin.title?.display("zh") ?: plugin.name,
                    color = BrewTextBright,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                item(key = "head") {
                    // Hero（2026-11-23 对齐应用商店详情页）：88dp 分类图标 + 25sp SemiBold
                    // 标题 + 珊瑚色分类名 + 版本 pill + 作者 muted；已装/可更新状态保留。
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(88.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(BrewInfo.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (heroIcon != null) {
                                Icon(heroIcon, contentDescription = null, tint = BrewInfo, modifier = Modifier.size(48.dp))
                            } else {
                                Text(
                                    text = (plugin.title?.display("zh") ?: plugin.name).take(1).uppercase(),
                                    color = BrewChat,
                                    fontSize = 32.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                        Column(
                            modifier = Modifier
                                .padding(start = 16.dp)
                                .weight(1f),
                        ) {
                            Text(
                                plugin.title?.display("zh") ?: plugin.name,
                                color = BrewTextBright,
                                fontSize = 25.sp,
                                fontWeight = FontWeight.SemiBold,
                                lineHeight = 29.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            // 通道名（2026-12-18 分类改版）：标题下第一行显示
                            // 「装成什么」（壁纸/侧栏/主题…）——这是用户真正要问的问题。
                            // 官方 16 类降级到下面的 meta 行（插件在 dsh 生态里属哪类业务）。
                            channel?.let { ch ->
                                DshChannelSupport.labelRes(ch)?.let { res ->
                                    Text(
                                        stringResource(res),
                                        color = BrewCoral,
                                        fontSize = 14.sp,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                            }
                            rec?.let {
                                Text(
                                    stringResource(R.string.plugin_center_rec_version, it.version),
                                    color = BrewMuted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                            plugin.author?.let {
                                Text(
                                    stringResource(R.string.plugin_center_author, it),
                                    color = BrewMuted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            installed?.let {
                                if (it.updateAvailable && rec != null) {
                                    Text(
                                        stringResource(R.string.plugin_center_update_badge, rec.version),
                                        color = BrewWarning,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                } else {
                                    Text(
                                        stringResource(R.string.plugin_center_installed_badge, it.version ?: ""),
                                        color = BrewSuccess,
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                compat?.let { c ->
                    item(key = "compat") {
                        Column(Modifier.padding(top = 10.dp)) {
                            Text(
                                stringResource(compatLabelRes(c.state)),
                                color = compatColor(c.state),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                stringResource(
                                    R.string.plugin_center_compat_baseline,
                                    c.baseline,
                                    stringResource(compatEvidenceRes(c.evidence)),
                                ),
                                color = BrewMuted,
                                fontSize = 11.sp,
                            )
                            // 判据原文（如 "runtime … not in range …"）：让用户能看到为什么，
                            // 而不是只看到一句无法复核的「不兼容」。
                            c.detail?.let { reason ->
                                Text(reason, color = BrewMuted, fontSize = 11.sp)
                            }
                        }
                    }
                }
                // ── P0 L0 清单翻译（2026-12-16）：判定依据 + 清单事实 ──
                // 有清单就明写「依据是 package.json 的哪些字段」，没清单就写「按索引线索推断」，
                // 并且如实写出客户端半/宿主依赖——不把「猜的」和「读到的」混在一起。
                item(key = "manifest") {
                    val facts = remember(plugin.name, meta?.packageJson) {
                        DshPluginCenterSupport.factsOf(plugin.name, meta?.packageJson)
                    }
                    Column(Modifier.padding(top = 12.dp)) {
                        Text(
                            stringResource(R.string.plugin_center_manifest_title),
                            color = BrewTextBright,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stringResource(
                                if (support.basis == DshPluginCenterSupport.Basis.MANIFEST) {
                                    R.string.plugin_center_manifest_basis_manifest
                                } else {
                                    R.string.plugin_center_manifest_basis_index
                                },
                            ),
                            color = BrewMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        if (facts != null) {
                            Text(
                                if (facts.hasClientEntry) {
                                    stringResource(R.string.plugin_center_manifest_client_web, facts.clientInject.size)
                                } else {
                                    stringResource(R.string.plugin_center_manifest_client_none)
                                },
                                color = BrewMuted,
                                fontSize = 11.sp,
                            )
                            if (facts.hostModules.isNotEmpty()) {
                                Text(
                                    stringResource(R.string.plugin_center_manifest_host, facts.hostModules.size),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }
                (plugin.description?.display("zh") ?: meta?.description)?.let { desc ->
                    item(key = "desc") {
                        Text(
                            desc,
                            color = BrewTextBright,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                }
                // ── 阶段 D（2026-11-24）：能力声明 → Lab 授予结论 ──
                // 判据来源是 package.json 的 dsh.capabilities（DshPluginMetaCache 缓存的
                // manifest 原文）。Lab 插件跑在 WebView 沙箱而不是 cordis 进程，所以绝大多数
                // 能力架构性不可用——这里**如实分档**，不让用户以为"装了就有这些权限"。
                item(key = "caps") {
                    val caps = remember(meta?.packageJson) {
                        DshPluginCenterSupport.capabilitySummary(meta?.packageJson)
                    }
                    Column(Modifier.padding(top = 14.dp)) {
                        Text(
                            stringResource(R.string.plugin_center_caps_title),
                            color = BrewTextBright,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        when {
                            caps == null -> {
                                Text(
                                    stringResource(R.string.plugin_center_caps_unsupported_title),
                                    color = BrewMuted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                Text(
                                    stringResource(R.string.plugin_center_caps_unsupported_hint),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                )
                            }
                            caps.declared == 0 -> Text(
                                stringResource(R.string.plugin_center_caps_none),
                                color = BrewMuted,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            else -> {
                                Text(
                                    stringResource(
                                        R.string.plugin_center_caps_summary,
                                        caps.declared, caps.granted + caps.wired, caps.bridged,
                                        caps.partial, caps.gated, caps.denied,
                                    ),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                caps.verdicts.forEach { v ->
                                    Row(
                                        modifier = Modifier.padding(top = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            v.capability,
                                            color = BrewText,
                                            fontSize = 12.sp,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            stringResource(capGrantRes(v.grant)),
                                            color = capGrantColor(v.grant),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                    // 承载方（真实域/类名）：BRIDGED 时这是"能用什么"的答案，
                                    // 比闸门名更有信息量，所以优先展示它
                                    v.bridge?.let { b ->
                                        Text(
                                            b,
                                            color = BrewMuted,
                                            fontSize = 10.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    // 闸门名（真实存在的 guard 类名）：说明"归谁管"
                                    v.gate?.let { g ->
                                        Text(
                                            g,
                                            color = BrewMuted,
                                            fontSize = 10.sp,
                                        )
                                    }
                                }
                                if (caps.unknown.isNotEmpty()) {
                                    Text(
                                        stringResource(
                                            R.string.plugin_center_caps_unknown,
                                            caps.unknown.joinToString(", "),
                                        ),
                                        color = BrewMuted,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                                if (caps.incompatible) {
                                    Text(
                                        stringResource(R.string.plugin_center_caps_blocked),
                                        color = BrewWarning,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                // ── C 诊断 UI（2026-11-24）：实验室运行时汇总 ──
                // ⚠️ 这是**全局**运行时（所有插件的表面/服务/命令），不是本插件的 ——
                // 标题下方明写作用域，避免用户误读成"这个插件占了这些"。
                item(key = "runtime") {
                    val diag = remember(metaTick) {
                        DshPluginCenterSupport.runtimeDiagnostics()
                    }
                    Column(Modifier.padding(top = 14.dp)) {
                        Text(
                            stringResource(R.string.plugin_center_runtime_title),
                            color = BrewTextBright,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stringResource(R.string.plugin_center_runtime_scope_hint),
                            color = BrewMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        if (diag.idle) {
                            Text(
                                stringResource(R.string.plugin_center_runtime_idle),
                                color = BrewMuted,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        } else {
                            Text(
                                stringResource(R.string.plugin_center_runtime_surfaces, diag.surfaceCount) +
                                    " · " + stringResource(R.string.plugin_center_runtime_services, diag.hostedServiceCount) +
                                    " · " + stringResource(R.string.plugin_center_runtime_commands, diag.commandCount),
                                color = BrewText,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            if (diag.occupiedSeats.isNotEmpty()) {
                                Text(
                                    stringResource(
                                        R.string.plugin_center_runtime_seats,
                                        diag.occupiedSeats.joinToString(", ") { it.name },
                                    ),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            if (diag.stubServiceCount > 0) {
                                Text(
                                    stringResource(
                                        R.string.plugin_center_runtime_stubs,
                                        diag.stubServiceCount,
                                    ),
                                    color = BrewWarning,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                                Text(
                                    stringResource(R.string.plugin_center_runtime_stub_warn),
                                    color = BrewWarning,
                                    fontSize = 11.sp,
                                )
                            }
                            if (diag.unsupportedServiceCount > 0) {
                                Text(
                                    stringResource(
                                        R.string.plugin_center_runtime_refused,
                                        diag.unsupportedServiceCount,
                                    ),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                                Text(
                                    stringResource(R.string.plugin_center_runtime_refused_warn),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }
                plugin.homepage?.let { hp ->
                    item(key = "homepage") {
                        Text(
                            stringResource(R.string.plugin_center_detail_homepage, hp),
                            color = BrewChat,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }
                plugin.repository?.let { repo ->
                    item(key = "repo") {
                        Text(
                            stringResource(R.string.plugin_center_detail_repo, repo.url),
                            color = BrewChat,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                if (meta == null) {
                    // 方案 B 懒探测进行中（2026-11-23）：npm manifest 拉取与定性需要一两秒
                    item(key = "probing") {
                        Text(
                            stringResource(R.string.plugin_center_probing),
                            color = BrewMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }
                item(key = "route") {
                    Column(Modifier.padding(top = 10.dp)) {
                        RouteLines(route, installable)
                    }
                }
                if (installable) {
                    item(key = "install") {
                        // 商店风大安装按钮（2026-11-23）：实心 BrewChat 通栏圆角药丸，
                        // 替换原来的小号 TextButton
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 16.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(BrewChat)
                                .clickable { onInstall(route) }
                                .padding(vertical = 13.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                stringResource(R.string.plugin_center_install),
                                color = BrewBg,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
                item(key = "ver-head") {
                    Text(
                        stringResource(R.string.plugin_center_detail_versions),
                        color = BrewTextBright,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp),
                    )
                }
                items(plugin.versions, key = { it.version }) { v ->
                    val srcLabel = when (v.source) {
                        is DshPluginIndex.Source.Npm -> "npm"
                        is DshPluginIndex.Source.Git -> "git"
                    }
                    Text(
                        "v${v.version}  ·  ${dateFormat.format(Date(v.publishTimestamp * 1000))}  ·  $srcLabel",
                        color = BrewMuted,
                        fontSize = 12.sp,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }
    }
}
