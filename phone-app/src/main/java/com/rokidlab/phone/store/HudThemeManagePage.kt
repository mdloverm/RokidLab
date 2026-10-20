package com.rokidlab.phone.store

import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.tools.GlassHudToolProvider
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanel
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewRed
import com.rokidlab.phone.design.BrewTextBright
import com.rokidlab.phone.glasses.HudDsl
import com.rokidlab.phone.glasses.HudSceneCanvas
import com.rokidlab.phone.glasses.HudThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * HUD 主题管理子页（2026-10-20，AIUI 应用管理同款形态）：列出已保存主题，
 * 支持 应用到眼镜 / 实时预览 / 导出分享 / 导入 / 删除。
 * 主题数据全部在 [HudThemeStore]（filesDir/hud_themes/），本页只做展示与调度。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HudThemeManagePage(
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var themes by remember { mutableStateOf(HudThemeStore.list(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<HudThemeStore.Theme?>(null) }
    // 眼镜端当前常驻的主题 id（HudThemeStore 持久化；该主题的「应用」切「停止」）
    var activeId by remember { mutableStateOf(HudThemeStore.activeId(ctx)) }
    // 点缩略图 → 实时动画预览（复用 hud:// 路由的画布，非静态图）
    var previewing by remember { mutableStateOf<HudThemeStore.Theme?>(null) }
    val df = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    fun runOp(block: () -> String) {
        scope.launch {
            busy = true
            val msg = withContext(Dispatchers.IO) { block() }
            busy = false
            toast(msg)
        }
    }

    // 导入 .hudtheme（zip）：拷到 cache 再解析落库（状态只在主线程写）
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                val msg = withContext(Dispatchers.IO) {
                    val tmp = File(ctx.cacheDir, "import_${System.currentTimeMillis()}.hudtheme")
                    runCatching {
                        ctx.contentResolver.openInputStream(uri)?.use { input ->
                            tmp.outputStream().use { output -> input.copyTo(output) }
                        } ?: return@withContext ctx.getString(R.string.hud_theme_import_read_fail)
                        val t = HudThemeStore.import(ctx, tmp)
                        if (t != null) ctx.getString(R.string.hud_theme_import_ok, t.name)
                        else ctx.getString(R.string.hud_theme_import_bad)
                    }.onFailure { }
                        .getOrElse { ctx.getString(R.string.hud_theme_import_bad) }
                        .also { tmp.delete() }
                }
                themes = HudThemeStore.list(ctx)
                busy = false
                toast(msg)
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
            // 顶栏：标题 + 完成
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.hud_theme_title),
                    color = BrewTextBright,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onBack) {
                    Text(stringResource(R.string.done), color = BrewChat, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(12.dp))

            // 导入主题包
            Button(
                onClick = { importLauncher.launch(arrayOf("*/*")) },
                enabled = !busy,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = BrewChat, contentColor = BrewBg),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.hud_theme_import_btn), fontWeight = FontWeight.Bold)
            }
            if (busy) {
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.hud_theme_busy), color = BrewMuted, fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))

            if (themes.isEmpty()) {
                Text(
                    text = stringResource(R.string.hud_theme_empty),
                    color = BrewMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 40.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                ) {
                    themes.forEach { t ->
                        val bmp = remember(t.id) { HudThemeStore.previewBitmap(ctx, t.id) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(BrewPanel)
                                .border(1.dp, BrewBorder, RoundedCornerShape(12.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 静态缩略图（保存时渲染的首帧）；点击 → 实时动画预览
                            Box(
                                modifier = Modifier
                                    .size(width = 66.dp, height = 88.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(androidx.compose.ui.graphics.Color(0xFF050805))
                                    .clickable(enabled = !busy) { previewing = t },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = t.name,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Text("HUD", color = BrewMuted, fontSize = 11.sp)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = t.name,
                                    color = BrewTextBright,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = df.format(Date(t.updatedAt)),
                                    color = BrewMuted,
                                    fontSize = 11.sp,
                                )
                                Spacer(Modifier.height(8.dp))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (activeId == t.id) {
                                        ActionText(stringResource(R.string.hud_theme_stop), !busy, color = BrewRed) {
                                            runOp {
                                                if (GlassHudToolProvider.hideHud(ctx)) {
                                                    activeId = null
                                                    ctx.getString(R.string.hud_theme_stop_ok)
                                                } else {
                                                    ctx.getString(R.string.hud_theme_stop_fail)
                                                }
                                            }
                                        }
                                    } else {
                                        ActionText(stringResource(R.string.hud_theme_apply), !busy) {
                                            runOp {
                                                val err = GlassHudToolProvider.applyDsl(ctx, t.dsl, t.id)
                                                if (err == null) {
                                                    activeId = t.id
                                                    ctx.getString(R.string.hud_theme_apply_ok, t.name)
                                                } else {
                                                    err
                                                }
                                            }
                                        }
                                    }
                                    ActionText(stringResource(R.string.hud_theme_share), !busy) {
                                        runOp {
                                            val f = HudThemeStore.export(ctx, t.id)
                                            if (f == null) {
                                                ctx.getString(R.string.hud_theme_export_fail)
                                            } else {
                                                shareTheme(ctx, f)
                                                ctx.getString(R.string.hud_theme_export_ok)
                                            }
                                        }
                                    }
                                    ActionText(stringResource(R.string.hud_theme_delete), !busy) {
                                        pendingDelete = t
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 删除确认
    pendingDelete?.let { t ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.hud_theme_delete_confirm_title), color = BrewTextBright) },
            text = { Text(stringResource(R.string.hud_theme_delete_confirm, t.name), color = BrewMuted) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    runOp {
                        val ok = HudThemeStore.delete(ctx, t.id)
                        themes = HudThemeStore.list(ctx)
                        if (ok && activeId == t.id) { // 删的是常驻主题 → 无从「停止」，一并清状态
                            HudThemeStore.setActiveId(ctx, null)
                            activeId = null
                        }
                        if (ok) ctx.getString(R.string.hud_theme_delete_ok)
                        else ctx.getString(R.string.hud_theme_delete_fail)
                    }
                }) { Text(stringResource(R.string.delete), color = BrewChat) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.chat_key_dialog_cancel), color = BrewMuted)
                }
            },
        )
    }

    // 实时动画预览（与对话流预览卡同源画布）
    previewing?.let { t ->
        val scene = remember(t.id) { runCatching { HudDsl.parse(t.dsl) }.getOrNull() }
        Dialog(
            onDismissRequest = { previewing = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(BrewBg.copy(alpha = 0.97f))
                    .clickable(onClick = { previewing = null })
                    .padding(horizontal = 12.dp, vertical = 44.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = t.name,
                    color = BrewTextBright,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                if (scene != null) {
                    HudSceneCanvas(scene, Modifier.fillMaxWidth())
                } else {
                    Text(stringResource(R.string.hud_theme_dsl_bad), color = BrewMuted, fontSize = 13.sp)
                }
            }
        }
    }
}

/** 主题包分享（FileProvider cache-path 已覆盖 cacheDir 全目录） */
private fun shareTheme(ctx: android.content.Context, file: File) {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(intent, file.name))
}
