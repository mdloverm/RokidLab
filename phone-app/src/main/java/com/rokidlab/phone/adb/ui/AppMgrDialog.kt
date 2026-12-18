package com.rokidlab.phone.adb.ui

import com.rokidlab.phone.adb.AdbShellClient
import com.rokidlab.phone.design.*
import com.rokidlab.phone.R
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import android.provider.DocumentsContract

@Composable
fun AppMgrDialog(
    client: AdbShellClient?,
    connected: Boolean,
    scope: kotlinx.coroutines.CoroutineScope,
    getOrConnect: ((AdbShellClient?) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    AdbDialogContent(
        ctx.getString(R.string.app_manager), BrewCyan, client, connected, scope, getOrConnect, onDismiss,
        icon = null,
        subtitle = ctx.getString(R.string.app_manager_subtitle),
    ) { c ->
        var packages by remember { mutableStateOf(emptyList<String>()) }
        var disabledPkgs by remember { mutableStateOf(emptySet<String>()) }
        var showSystem by remember { mutableStateOf(false) }
        var search by remember { mutableStateOf("") }
        var loading by remember { mutableStateOf(true) }
        var selectedPkg by remember { mutableStateOf("") }
        var extractPkg by remember { mutableStateOf("") }
        var statusMsg by remember { mutableStateOf("") }
        // 提取进度（0f~1f）与进行中标志：从眼镜拉 APK 是秒级到分钟级的长操作，必须有可见反馈
        var extractProgress by remember { mutableStateOf(0f) }
        var extracting by remember { mutableStateOf(false) }
        // 操作执行中标志：卸载/停用等经蓝牙 ADB 是秒级长操作，期间必须给出可见反馈并禁用按钮，
        // 避免用户以为没点上而连点（会重复卸载/启动）
        var actionBusy by remember { mutableStateOf(false) }

        val filtered = if (search.isBlank()) packages else packages.filter { it.contains(search, ignoreCase = true) }
        val isSelectedFrozen = selectedPkg.isNotEmpty() && (selectedPkg in disabledPkgs)

        LaunchedEffect(showSystem) {
            Log.w("AppMgr", "LaunchedEffect start showSystem=$showSystem")
            loading = true; selectedPkg = ""
            try { packages = withContext(Dispatchers.IO) { c.listPackages(showSystem) } } catch (e: Throwable) { Log.w("AppMgr", "listPackages FAILED: ${e.message}") }
            try { disabledPkgs = withContext(Dispatchers.IO) { c.listDisabledPackages() } } catch (e: Throwable) { Log.w("AppMgr", "listDisabled FAILED: ${e.message}") }
            loading = false
        }

        fun refreshAll(from: String = "unknown") {
            kotlin.runCatching {
                scope.launch {
                    loading = true; selectedPkg = ""
                    // 必须先失效包名缓存：listPackages 有 60s TTL，直接刷新会拿到旧列表，
                    // 表现为「卸载后点了刷新列表也不变」
                    withContext(Dispatchers.IO) { c.invalidatePackageCache() }
                    try { packages = withContext(Dispatchers.IO) { c.listPackages(showSystem) } } catch (e: Throwable) { Log.w("AppMgr", "refreshAll listPackages FAILED: ${e.message}") }
                    try { disabledPkgs = withContext(Dispatchers.IO) { c.listDisabledPackages() } } catch (e: Throwable) { Log.w("AppMgr", "refreshAll listDisabled FAILED: ${e.message}") }
                    loading = false
                }
            }
        }

        fun doAction(action: suspend (String) -> String, pkg: String, shouldRefresh: Boolean = true) {
            if (actionBusy) return
            kotlin.runCatching {
                actionBusy = true
                scope.launch(Dispatchers.IO) {
                    try {
                        val result = action(pkg)
                        withContext(Dispatchers.Main) {
                            statusMsg = result.lines().firstOrNull { it.isNotBlank() } ?: ctx.getString(R.string.done_label)
                            actionBusy = false
                            if (shouldRefresh) refreshAll("after_action")
                        }
                    } catch (e: Throwable) {
                        withContext(Dispatchers.Main) {
                            statusMsg = "${ctx.getString(R.string.error_label)}: ${e.message}"
                            actionBusy = false
                        }
                    }
                }
            }
        }

        @Composable
        fun ActionButton(label: String, color: Color, enabled: Boolean = true, onClick: () -> Unit) {
            Box(
                Modifier.height(36.dp).clip(BrewShapeSmall)
                    .background(color.copy(alpha = if (enabled) 0.12f else 0.05f))
                    .border(1.dp, color.copy(alpha = if (enabled) 0.6f else 0.2f), BrewShapeSmall)
                    .clickable(enabled = enabled, onClick = onClick)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) { Text(label, color = if (enabled) color else color.copy(alpha = 0.35f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
        }

        // ── 提取目录选择器（SAF）：让用户把 APK 存到自选的手机目录 ──
        val dirPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) {
                statusMsg = ctx.getString(R.string.extract_no_dir)
                return@rememberLauncherForActivityResult
            }
            val pkg = extractPkg
            if (pkg.isEmpty()) return@rememberLauncherForActivityResult
            // 持久化权限，便于后续访问；失败不影响本次写入
            kotlin.runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            scope.launch(Dispatchers.IO) {
                withContext(Dispatchers.Main) { extracting = true; extractProgress = 0f }
                val tmp = c?.pullApkToCache(pkg) { done, total ->
                    // 回调在 IO 线程，Compose 状态只能在主线程写
                    if (total > 0) scope.launch(Dispatchers.Main) { extractProgress = done.toFloat() / total }
                }
                withContext(Dispatchers.Main) { extracting = false }
                if (tmp == null) {
                    withContext(Dispatchers.Main) { statusMsg = ctx.getString(R.string.extract_pull_failed) }
                    return@launch
                }
                try {
                    val docName = "$pkg.apk"
                    val treeDocId = DocumentsContract.getTreeDocumentId(uri)
                    val dirUri = DocumentsContract.buildDocumentUriUsingTree(uri, treeDocId)
                    val docUri = DocumentsContract.createDocument(
                        ctx.contentResolver, dirUri, "application/vnd.android.package-archive", docName
                    ) ?: throw Exception("create failed")
                    ctx.contentResolver.openOutputStream(docUri)?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    } ?: throw Exception("open stream failed")
                    tmp.delete()
                    withContext(Dispatchers.Main) { statusMsg = ctx.getString(R.string.extract_saved, docName) }
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) { statusMsg = "${ctx.getString(R.string.error_label)}: ${e.message}" }
                }
            }
        }

        Column(Modifier.fillMaxWidth()) {
            // ── 搜索栏 ──
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    value = search,
                    onValueChange = { search = it },
                    singleLine = true,
                    textStyle = TextStyle(color = BrewCoral, fontSize = 16.sp),
                    cursorBrush = SolidColor(BrewCoral),
                    modifier = Modifier.weight(1f).height(38.dp)
                        .clip(BrewShapeSmall)
                        .border(1.dp, BrewCoral.copy(alpha = 0.2f), BrewShapeSmall)
                        .padding(horizontal = 12.dp),
                    decorationBox = { innerTextField ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                            if (search.isEmpty()) {
                                Text(
                                    ctx.getString(R.string.search_apps_placeholder),
                                    color = BrewCoral.copy(alpha = 0.4f),
                                    fontSize = 16.sp,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.height(38.dp).clip(BrewShapeMedium)
                        .background(if (showSystem) BrewCoral.copy(alpha = 0.2f) else Color.Transparent)
                        .border(1.dp, if (showSystem) BrewCoral else BrewBorder, BrewShapeMedium)
                        .clickable { showSystem = !showSystem; selectedPkg = "" }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) { Text(if (showSystem) ctx.getString(R.string.filter_all) else ctx.getString(R.string.filter_third_party), color = if (showSystem) BrewCoral else BrewMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                Spacer(Modifier.width(6.dp))
                val refreshTransition = rememberInfiniteTransition(label = "refreshSpin")
                val refreshAngle by refreshTransition.animateFloat(initialValue = 0f, targetValue = 360f, animationSpec = infiniteRepeatable(tween(800, easing = LinearEasing)), label = "refreshAngle")
                Box(
                    Modifier.size(38.dp).clip(BrewShapeMedium)
                        .background(BrewCoral.copy(alpha = 0.12f))
                        .border(1.dp, BrewCoral.copy(alpha = 0.5f), BrewShapeMedium)
                        .clickable { refreshAll("refresh_icon") },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Outlined.Refresh, contentDescription = ctx.getString(R.string.refresh), tint = BrewCoral, modifier = Modifier.size(22.dp).graphicsLayer { rotationZ = if (loading) refreshAngle else 0f }) }
            }
            Spacer(Modifier.height(8.dp))

            // ── 选中应用操作区 ──
            Box(
                Modifier.fillMaxWidth().clip(BrewShapeMedium)
                    .background(if (selectedPkg.isNotEmpty()) BrewCoral.copy(alpha = 0.06f) else Color.Transparent)
                    .border(if (selectedPkg.isNotEmpty()) 1.dp else 0.dp, BrewCoral.copy(alpha = 0.15f), BrewShapeMedium)
                    .padding(12.dp),
            ) {
                if (selectedPkg.isNotEmpty()) {
                    Column {
                        Text(selectedPkg, color = BrewCoral, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ActionButton(ctx.getString(R.string.launch), BrewCoral, enabled = !actionBusy) { doAction({ c.launchApp(it) }, selectedPkg) }
                            ActionButton(ctx.getString(R.string.uninstall), BrewPurple, enabled = !actionBusy) { doAction({ c.uninstallApp(it) }, selectedPkg) }
                            ActionButton(if (isSelectedFrozen) ctx.getString(R.string.unfreeze) else ctx.getString(R.string.freeze), if (isSelectedFrozen) BrewTeal else BrewAmber, enabled = !actionBusy) {
                                if (isSelectedFrozen) doAction({ c.enableApp(it) }, selectedPkg) else doAction({ c.disableApp(it) }, selectedPkg)
                            }
                            ActionButton(ctx.getString(R.string.extract), BrewPink, enabled = !actionBusy && !extracting) {
                                extractPkg = selectedPkg
                                dirPickerLauncher.launch(null)
                            }
                        }
                    }
                } else {
                    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) { Text(ctx.getString(R.string.select_app_below), color = BrewMuted.copy(alpha = 0.5f), fontSize = 13.sp) }
                }
            }

            // ── 状态消息 ──
            if (statusMsg.isNotEmpty()) { Spacer(Modifier.height(4.dp)); Text("  $statusMsg", color = if (statusMsg.startsWith(ctx.getString(R.string.error_label))) BrewRed else BrewCoral, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }

            // ── 操作执行中：蓝牙 ADB 往返是秒级长操作，必须有进行中反馈（否则看起来像点了没反应） ──
            if (actionBusy) {
                Spacer(Modifier.height(4.dp))
                val spinTransition = rememberInfiniteTransition(label = "actionSpin")
                val spinAngle by spinTransition.animateFloat(initialValue = 0f, targetValue = 360f, animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)), label = "actionAngle")
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 2.dp)) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = null,
                        tint = BrewCoral,
                        modifier = Modifier.size(13.dp).graphicsLayer { rotationZ = spinAngle },
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(ctx.getString(R.string.action_running), color = BrewCoral.copy(alpha = 0.8f), fontSize = 12.sp)
                }
            }

            // ── 提取进度：拉取期间显示百分比与进度条 ──
            if (extracting) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "  " + String.format(ctx.getString(R.string.extract_progress_fmt), (extractProgress * 100).toInt()),
                    color = BrewCoral, fontSize = 12.sp,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                        .background(BrewCoral.copy(alpha = 0.15f)),
                ) {
                    Box(
                        Modifier.fillMaxWidth(extractProgress.coerceIn(0f, 1f)).height(4.dp)
                            .background(BrewCoral),
                    )
                }
            }

            // ── 计数 ──
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 2.dp)) {
                Text(String.format(ctx.getString(R.string.app_count_fmt), filtered.size), color = BrewMuted, fontSize = 12.sp)
                if (loading) { Spacer(Modifier.width(8.dp)); Text(ctx.getString(R.string.updating_dots), color = BrewCoral.copy(alpha = 0.6f), fontSize = 11.sp) }
            }
            Spacer(Modifier.height(6.dp))

            // ── 应用列表 ──
            Box(Modifier.fillMaxWidth().heightIn(max = 430.dp).verticalScroll(rememberScrollState())) {
                if (loading && packages.isEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { Text(ctx.getString(R.string.loading), color = BrewMuted, fontSize = 14.sp) }
                } else {
                    Column {
                        filtered.forEach { pkg ->
                            val isSelected = pkg == selectedPkg
                            val isFrozen = pkg in disabledPkgs
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) BrewCoral.copy(alpha = 0.1f) else BrewBg)
                                    .border(if (isSelected) 1.dp else 0.dp, BrewCoral.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                                    .clickable { selectedPkg = if (isSelected) "" else pkg }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(pkg, color = if (isSelected) BrewCoral else BrewText, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (isFrozen) { Text(" ❄️", color = BrewInfo.copy(alpha = 0.8f), fontSize = 12.sp); Spacer(Modifier.width(4.dp)) }
                                if (isSelected) Text("  ✓", color = BrewCoral, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.height(3.dp))
                        }
                    }
                }
            }
        }
    }
}
